import { useState, useEffect, useCallback, useRef, lazy, Suspense, useSyncExternalStore } from "react";
import { invoke } from "@tauri-apps/api/core";
import { open } from "@tauri-apps/plugin-shell";
import { useTranslation } from "react-i18next";
import InputBar from "./components/InputBar";
import HistorySheet from "./components/HistorySheet";
import WorkspaceSheet from "./components/WorkspaceSheet";
import PreviewSheet from "./components/PreviewSheet";
import { useChat, type ConversationEntry } from "./hooks/useChat";
import {
  gatewayClaiming,
  gatewayStatus,
  subscribeGateway,
  fetchGatewayQuota,
  quotaPercentUsed,
  type GatewayStatus,
} from "./lib/gateway";
import i18n from "./i18n";

// Lazy-load heavy panels that aren't needed on initial render or during
// workspace/conversation switches.
const ChatView = lazy(() => import("./components/ChatView"));
const Settings = lazy(() => import("./components/Settings"));
const ScheduledTasksPanel = lazy(() => import("./components/ScheduledTasksPanel"));
const SearchPalette = lazy(() => import("./components/SearchPalette"));
import { useScheduledTasks } from "./hooks/useScheduledTasks";
import type {
  EngineModelConfigs,
  KbSearchResult,
  PreviewRequest,
  PreviewTarget,
  TaskRunRecord,
} from "./types";
import { bootstrap, getConfig, getHistory, updateConfig } from "./lib/storage";
import { LANGUAGE_NAMES, SUPPORTED_LANGUAGES } from "./i18n";

// Brand mark — same art as the app/README icon.
const iconUrl = new URL("./assets/icon.svg", import.meta.url).href;
const WELCOME_FLAG = "pixie.welcomed";
const KB_TOGGLE_KEY = "pixie.kbEnabled";

type ThemeSetting = "system" | "dark" | "light";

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
    <div className="welcome">
      <div className="welcome-logo brand-gradient">
        <img src={iconUrl} alt="Pixie" style={{ width: 48, height: 48 }} />
      </div>
      <div className="flex items-center gap-3">
        <div className="w-4 h-4 border-2 border-[var(--accent)] border-t-transparent rounded-full animate-spin" />
      </div>
    </div>
  );
}

/** First-launch welcome page: one button, everything else is pre-configured. */
function Welcome({ onStart, starting }: { onStart: () => void; starting: boolean }) {
  const { t } = useTranslation();
  const [current, setCurrent] = useState(() => i18n.language || "zh");
  const isSystem = !localStorage.getItem("i18nextLng");

  const pick = (code: string | null) => {
    if (code === null) {
      localStorage.removeItem("i18nextLng");
      void i18n.changeLanguage(); // re-detect from the system
    } else {
      void i18n.changeLanguage(code);
    }
    setCurrent(i18n.language);
  };

  return (
    <div className="welcome">
      <div className="welcome-logo brand-gradient">
        <img src={iconUrl} alt="Pixie" style={{ width: 52, height: 52 }} />
      </div>
      <div className="welcome-tagline">{t("welcome.tagline")}</div>
      <div className="welcome-sub">{t("welcome.sub")}</div>
      <button
        className="btn btn-primary welcome-start"
        onClick={onStart}
        disabled={starting}
      >
        {starting ? (
          <span className="flex items-center gap-2">
            <span
              className="inline-block w-4 h-4 border-2 border-white/40 border-t-white rounded-full animate-spin"
            />
            {t("welcome.preparing")}
          </span>
        ) : (
          t("welcome.start")
        )}
      </button>
      <div className="welcome-langs">
        <button
          className={isSystem ? "active" : ""}
          onClick={() => pick(null)}
        >
          {t("language.followSystem")}
        </button>
        {SUPPORTED_LANGUAGES.map((l, i) => (
          <span key={l.code} className="flex items-center gap-2">
            {i > 0 && <span className="dot">·</span>}
            <button
              className={current === l.code && !isSystem ? "active" : ""}
              onClick={() => pick(l.code)}
            >
              {LANGUAGE_NAMES[l.code]}
            </button>
          </span>
        ))}
      </div>
    </div>
  );
}

/** A toast with an optional action (used for delete → 撤销). */
interface ToastState {
  message: string;
  actionLabel?: string;
  onAction?: () => void;
}

function AppShell() {
  const { t } = useTranslation();
  const [mainView, setMainView] = useState<"chat" | "tasks" | "settings">("chat");
  const [theme, setTheme] = useState<ThemeSetting>(() => {
    const saved = getConfig().theme;
    return saved === "dark" || saved === "light" ? saved : "system";
  });
  const [systemPrompt, setSystemPrompt] = useState(() => getConfig().systemPrompt);
  const [engineModelConfigs, setEngineModelConfigs] = useState<EngineModelConfigs>(
    () => getConfig().engineModelConfigs,
  );

  const [defaultVaultPath, setDefaultVaultPath] = useState<string | null>(null);
  const [backfillStatus, setBackfillStatus] = useState<string | null>(null);
  // Composer drafts are kept per conversation (keyed by conversation id).
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const composerRef = useRef<HTMLTextAreaElement>(null);
  const [previewTarget, setPreviewTarget] = useState<PreviewTarget | null>(null);
  const [historyOpen, setHistoryOpen] = useState(false);
  const [workspaceOpen, setWorkspaceOpen] = useState(false);
  const [searchOpen, setSearchOpen] = useState(false);
  const [kbEnabled, setKbEnabled] = useState(
    () => localStorage.getItem(KB_TOGGLE_KEY) === "1",
  );
  const [toast, setToast] = useState<ToastState | null>(null);
  const toastTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [confirmState, setConfirmState] = useState<{
    title: string;
    desc: string;
    onConfirm: () => void;
  } | null>(null);

  const {
    unifiedConversations,
    activeConversation,
    activeId,
    isGenerating,
    generatingIds,
    defaultEngine,
    defaultWorkspacePath,
    changeDefaultWorkspace,
    workspaces,
    activeWorkspace,
    activeWorkspaceId,
    error,
    claimGatewayKey,
    addWorkspace,
    selectWorkspace,
    createConversation,
    switchConversation,
    renameConversation,
    setConversationModel,
    deleteConversation,
    restoreConversation,
    deleteMessage,
    retryUserMessage,
    sendMessage,
    stopGeneration,
    clearError,
    addScheduledRun,
    addRunningTask,
  } = useChat(engineModelConfigs);

  // Fresh install: no conversations ever + no saved flag → the welcome page.
  const [showWelcome, setShowWelcome] = useState(
    () => !localStorage.getItem(WELCOME_FLAG),
  );
  const [starting, setStarting] = useState(false);

  // Externally-driven gateway state for the preparing strip / banners.
  const claiming = useSyncExternalStore(subscribeGateway, gatewayClaiming);
  const gateway = useSyncExternalStore(subscribeGateway, gatewayStatus, gatewayStatus);
  const [quotaWarn, setQuotaWarn] = useState(false);

  const handleToggleKb = useCallback(() => {
    setKbEnabled((v) => {
      localStorage.setItem(KB_TOGGLE_KEY, v ? "0" : "1");
      return !v;
    });
  }, []);

  const showToast = useCallback((next: ToastState) => {
    if (toastTimerRef.current) clearTimeout(toastTimerRef.current);
    setToast(next);
    toastTimerRef.current = setTimeout(() => setToast(null), 5000);
  }, []);

  // Quota warning: fetch once per key state change; warn at ≥95% used.
  useEffect(() => {
    let cancelled = false;
    (async () => {
      if (!gateway?.hasKey || gateway.activeSource !== "gateway") {
        setQuotaWarn(false);
        return;
      }
      const reply = await fetchGatewayQuota();
      if (cancelled || !reply?.ok || !reply.quota) return;
      const pct = quotaPercentUsed(reply.quota);
      setQuotaWarn(pct !== null && pct >= 95);
    })();
    return () => {
      cancelled = true;
    };
  }, [gateway?.hasKey, gateway?.activeSource, gateway?.keyMask]);

  // Theme: resolve "system" through prefers-color-scheme.
  const resolvedTheme: "dark" | "light" = (() => {
    if (theme !== "system") return theme;
    if (typeof window.matchMedia !== "function") return "dark";
    return window.matchMedia("(prefers-color-scheme: light)").matches ? "light" : "dark";
  })();

  useEffect(() => {
    document.documentElement.setAttribute("data-theme", resolvedTheme);
    updateConfig({ theme });
  }, [resolvedTheme, theme]);

  useEffect(() => {
    if (theme !== "system" || typeof window.matchMedia !== "function") return;
    const mql = window.matchMedia("(prefers-color-scheme: light)");
    const onChange = () => {
      document.documentElement.setAttribute(
        "data-theme",
        mql.matches ? "light" : "dark",
      );
    };
    mql.addEventListener("change", onChange);
    return () => mql.removeEventListener("change", onChange);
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
   *  gateway key. */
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
    setHistoryOpen(false);
  }, []);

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
        invoke("initialize_kb_vault", { vaultPath: path }).catch(() => {});
      }
    } catch { /* ignore */ }
  }, []);
  const handleResetVault = useCallback(() => {
    updateConfig({ vaultPath: null });
  }, []);

  const handleBackfill = useCallback(async () => {
    setBackfillStatus(t("common.loading"));
    try {
      const vaultPath = getConfig().vaultPath ?? null;
      const missing = await invoke<
        { conversation_id: string; workspace_id: string; title: string }[]
      >("backfill_list", { vaultPath });
      if (missing.length === 0) {
        setBackfillStatus(t("settings.kbHint"));
        return;
      }
      setBackfillStatus(`${missing.length}`);
      const history = getHistory();
      let done = 0;
      for (const entry of missing) {
        const histEntry = history.find(
          (h) => h.conversation.id === entry.conversation_id,
        );
        if (!histEntry) continue;
        const conv = histEntry.conversation;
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
            subParts.push(msg.tools.map((tl: { name: string; rawInput?: string; input?: unknown; result?: string }) => {
              let line = `> **🔧 ${tl.name}**`;
              if (tl.rawInput) line += `\n> Input: \`${tl.rawInput.slice(0, 200)}\``;
              else if (tl.input) line += `\n> Input: \`${JSON.stringify(tl.input).slice(0, 200)}\``;
              if (tl.result) line += `\n> Result: ${tl.result.slice(0, 300)}`;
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
          setBackfillStatus(`${done}/${missing.length}`);
        } catch {
          // Skip failed entries.
        }
      }
      setBackfillStatus(`${t("common.done")} ${done}/${missing.length}`);
    } catch (e) {
      setBackfillStatus(`${t("common.error")}: ${e}`);
    }
  }, [t]);

  function stripHtmlTags(input: string): string {
    return input.replace(/<\/?[^>]+>/g, " ");
  }

  function sanitizeKbText(input: string, maxChars: number): string {
    let s = input ?? "";
    s = s.replace(/<details\b[\s\S]*?<\/details>/gi, " ");
    s = stripHtmlTags(s);
    s = s.replace(/!\[\[[^\]]+?\]\]/g, " ");
    s = s.replace(/\s+/g, " ").trim();
    if (s.length > maxChars) s = s.slice(0, maxChars) + " …";
    return s;
  }

  // Open a URL from a chat message in the system browser; open a file in the
  // preview sheet.
  const handleOpenPreview = useCallback((req: PreviewRequest) => {
    if (req.kind === "url") {
      void open(req.url);
      return;
    }
    const nonce = Date.now();
    setPreviewTarget({ kind: "file", path: req.path, nonce });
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
<summary>${t("chat.kbContext", { count: results.length })}</summary>

${entries}

</details>
`;
  }

  const handleDeleteConversation = useCallback(
    (id: string) => {
      const entry: ConversationEntry | undefined = unifiedConversations.find(
        (e) => e.conversation.id === id,
      );
      deleteConversation(id);
      if (entry) {
        showToast({
          message: t("history.deleted"),
          actionLabel: t("common.undo"),
          onAction: () => {
            restoreConversation(entry, false);
            setToast(null);
          },
        });
      }
    },
    [unifiedConversations, deleteConversation, restoreConversation, showToast, t],
  );

  // Per-conversation composer draft.
  const draftKey = activeId ?? `ws:${activeWorkspaceId ?? ""}`;
  const draft = drafts[draftKey] ?? "";
  const handleDraftChange = useCallback(
    (value: string) => setDrafts((prev) => ({ ...prev, [draftKey]: value })),
    [draftKey]
  );

  const {
    tasks: scheduledTasks,
    runs: taskRuns,
    create: createTask,
    update: updateTask,
    remove: deleteTask,
    toggle: toggleTask,
    runNow: runTaskNow,
  } = useScheduledTasks();

  // Surface completed scheduled runs as conversations in their workspace.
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

  /** Welcome → main: give the background key claim a moment to settle. */
  const handleStart = useCallback(async () => {
    setStarting(true);
    const deadline = Date.now() + 2500;
    while (Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 150));
      const s: GatewayStatus | null = gatewayStatus();
      if (s && (s.hasKey || s.activeSource === "custom")) break;
      if (!gatewayClaiming()) break; // settled (nothing more is coming)
    }
    localStorage.setItem(WELCOME_FLAG, "1");
    setStarting(false);
    setShowWelcome(false);
  }, []);

  // Splash until the engine statuses first arrive.
  if (showWelcome) {
    return (
      <div className="h-screen overflow-hidden safe-area-container">
        <Welcome onStart={() => void handleStart()} starting={starting} />
      </div>
    );
  }

  return (
    <div className="flex flex-col h-screen overflow-hidden bg-[var(--bg)] text-[var(--text)] safe-area-container">
      {/* Top bar — the four fixed items */}
      <header className="topbar shrink-0">
        <button
          className="tbtn"
          onClick={() => setHistoryOpen(true)}
          aria-label={t("nav.history")}
          title={t("nav.history")}
        >
          <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
            <circle cx="10" cy="10" r="7.5" stroke="currentColor" strokeWidth="1.6" />
            <path d="M10 6v4.2l2.8 1.8" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" />
          </svg>
        </button>
        <button
          className="chip"
          onClick={() => setWorkspaceOpen(true)}
          title={activeWorkspace?.path ?? t("workspace.title")}
        >
          <span>📁</span>
          <span className="chip-label">{activeWorkspace?.name ?? t("workspace.mine")}</span>
          <span style={{ fontSize: 10, opacity: 0.7 }}>▾</span>
        </button>
        <div style={{ flex: 1 }} />
        <button
          className="tbtn"
          onClick={() => setSearchOpen(true)}
          aria-label={t("nav.search")}
          title={t("nav.search")}
        >
          <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
            <circle cx="8.5" cy="8.5" r="5.5" stroke="currentColor" strokeWidth="1.6" />
            <path d="M13 13L17 17" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" />
          </svg>
        </button>
        <button
          className="tbtn"
          onClick={() => setMainView((v) => (v === "settings" ? "chat" : "settings"))}
          aria-label={t("nav.settings")}
          title={t("nav.settings")}
        >
          {mainView === "settings" ? (
            <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
              <path d="M5 5l10 10M15 5L5 15" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" />
            </svg>
          ) : (
            <svg width="20" height="20" viewBox="0 0 20 20" fill="none">
              <circle cx="10" cy="10" r="2.6" stroke="currentColor" strokeWidth="1.6" />
              <path
                d="M10 2.8v2m0 10.4v2M2.8 10h2m10.4 0h2M4.7 4.7l1.4 1.4m7.8 7.8l1.4 1.4m0-10.6l-1.4 1.4M6.1 13.9l-1.4 1.4"
                stroke="currentColor"
                strokeWidth="1.6"
                strokeLinecap="round"
              />
            </svg>
          )}
        </button>
      </header>

      {/* Preparing strip: a key claim is still running in the background */}
      {claiming && !error && (
        <div className="preparing-strip shrink-0" role="status">
          <span className="spin" />
          {t("welcome.preparing")}
        </div>
      )}

      {mainView === "chat" && (
        <>
          {error && (
            <div className="px-3 pt-2 shrink-0">
              <div className="banner banner-danger" role="alert">
                <div className="banner-body">
                  <div className="banner-main">{error.text}</div>
                  <div className="banner-actions">
                    {error.action === "claim-key" && (
                      <button
                        className="banner-btn"
                        onClick={() => void claimGatewayKey()}
                      >
                        {t("errors.retry")}
                      </button>
                    )}
                    {error.action === "settings" && (
                      <button className="banner-btn" onClick={openSettings}>
                        {t("modelError.openSettings")}
                      </button>
                    )}
                  </div>
                </div>
                <button
                  className="banner-close"
                  onClick={clearError}
                  aria-label={t("modelError.dismiss")}
                >
                  ✕
                </button>
              </div>
            </div>
          )}
          {quotaWarn && !error && (
            <div className="px-3 pt-2 shrink-0">
              <div className="banner banner-warning" role="status">
                <div className="banner-body">
                  <div className="banner-main">{t("errors.quotaWarning")}</div>
                  <div className="banner-sub">{t("errors.quotaWarningSub")}</div>
                </div>
                <button
                  className="banner-close"
                  onClick={() => setQuotaWarn(false)}
                  aria-label={t("common.close")}
                >
                  ✕
                </button>
              </div>
            </div>
          )}

          <Suspense fallback={<LoadingPanel />}>
            <ChatView
              conversation={activeConversation}
              isGenerating={isGenerating}
              onOpenPreview={handleOpenPreview}
              onRetryMessage={(convId, msgId) => void retryUserMessage(convId, msgId)}
              onDeleteMessage={(convId, msgId) => deleteMessage(convId, msgId)}
              onSuggestion={(text) => handleDraftChange(text)}
            />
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
                  sendMessage(msg, undefined, images);
                })();
              } else {
                sendMessage(msg, undefined, images);
              }
            }}
            onStop={() => stopGeneration()}
            isGenerating={isGenerating}
            hasWorkspace={!!activeWorkspace}
            onOpenWorkspace={() => setWorkspaceOpen(true)}
            value={draft}
            onChange={handleDraftChange}
            textareaRef={composerRef}
            workspacePath={activeWorkspace?.path ?? null}
            engine={activeConversation?.engine}
            model={activeConversation?.model}
            onModelChange={handleModelChange}
            engineModelConfigs={engineModelConfigs}
            kbEnabled={kbEnabled}
            onToggleKb={handleToggleKb}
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
            onDelete={(taskId) =>
              setConfirmState({
                title: t("tasks.deleteTitle"),
                desc: t("tasks.deleteDesc", {
                  name: scheduledTasks.find((x) => x.id === taskId)?.name ?? "",
                }),
                onConfirm: () => deleteTask(taskId),
              })
            }
            onToggle={toggleTask}
            onRunNow={async (taskId) => {
              try {
                const convId = await runTaskNow(taskId);
                const task = scheduledTasks.find((x) => x.id === taskId);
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
            theme={theme}
            onThemeChange={setTheme}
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
            onOpenTasks={() => setMainView("tasks")}
          />
        </Suspense>
      )}

      {/* Sheets (conditionally mounted so their local state resets on close) */}
      {historyOpen && (
        <HistorySheet
          onClose={() => setHistoryOpen(false)}
          conversations={unifiedConversations.map((e) => e.conversation)}
          activeId={activeId}
          generatingIds={generatingIds}
          onSelect={(id) => {
            setMainView("chat");
            switchConversation(id);
            setHistoryOpen(false);
          }}
          onNewChat={() => {
            setMainView("chat");
            createConversation(undefined, defaultEngine);
          }}
          onRename={renameConversation}
          onDelete={handleDeleteConversation}
        />
      )}

      {workspaceOpen && (
        <WorkspaceSheet
          key={activeWorkspaceId ?? "none"}
          onClose={() => setWorkspaceOpen(false)}
          workspaces={workspaces}
          activeWorkspaceId={activeWorkspaceId}
          onSelect={(id) => {
            setMainView("chat");
            selectWorkspace(id);
            setWorkspaceOpen(false);
          }}
          onPickFolder={() => void addWorkspace()}
          onOpenFile={(path) => handleOpenPreview({ kind: "file", path })}
        />
      )}

      {previewTarget && (
        <PreviewSheet
          key={JSON.stringify(previewTarget)}
          target={previewTarget}
          onClose={() => setPreviewTarget(null)}
        />
      )}

      {/* Search palette popup */}
      {searchOpen && (
        <Suspense fallback={null}>
          <SearchPalette
            onClose={() => setSearchOpen(false)}
            onOpenPreview={(path) => handleOpenPreview({ kind: "file", path })}
          />
        </Suspense>
      )}

      {/* Toast (undo delete) */}
      {toast && (
        <div className="toast" role="status">
          <span>{toast.message}</span>
          {toast.actionLabel && toast.onAction && (
            <button
              onClick={toast.onAction}
            >
              {toast.actionLabel}
            </button>
          )}
        </div>
      )}

      {/* In-app confirm dialog */}
      {confirmState && (
        <div className="confirm-mask" onClick={() => setConfirmState(null)}>
          <div className="confirm-card" onClick={(e) => e.stopPropagation()}>
            <div className="confirm-title">{confirmState.title}</div>
            <div className="confirm-desc">{confirmState.desc}</div>
            <div className="confirm-actions">
              <button className="btn btn-ghost btn-sm" onClick={() => setConfirmState(null)}>
                {t("common.cancel")}
              </button>
              <button
                className="btn btn-danger btn-sm"
                onClick={() => {
                  confirmState.onConfirm();
                  setConfirmState(null);
                }}
              >
                {t("common.delete")}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

/** Outer shell: load/migrate persisted state from disk before mounting AppShell. */
export default function App() {
  const [ready, setReady] = useState(false);
  useEffect(() => {
    let alive = true;
    bootstrap()
      .then(() => {
        if (alive) setReady(true);
      })
      .catch((e) => {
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
