import { useCallback, useEffect, useRef, useState, useSyncExternalStore, type ReactNode } from "react";
import { getVersion } from "@tauri-apps/api/app";
import { open } from "@tauri-apps/plugin-shell";
import { useTranslation } from "react-i18next";
import type { EngineStatus, AgentEngineId, EngineModelConfigs } from "../types";
import { AGENT_ENGINES, ENGINE_MODEL_FIELDS } from "../types";
import {
  daysRemaining,
  ensureGatewayModel,
  fetchGatewayQuota,
  fetchGatewayStatus,
  formatIsoDate,
  formatTokens,
  gatewayClaiming,
  gatewayStatus,
  hasCustomModelConfig,
  quotaPercentUsed,
  readGatewayKeyForCopy,
  reissueGatewayModel,
  subscribeGateway,
  GATEWAY_PORTAL_URL,
  type GatewayQuota,
} from "../lib/gateway";
import LanguageSelector from "./LanguageSelector";

// Brand mark — same art as the app/README icon.
const iconUrl = new URL("../assets/icon.svg", import.meta.url).href;

/** Copy text: the clipboard API first, and the old way for WebViews that
 *  restrict it (some Android builds). */
async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fall back to the old way.
  }
  try {
    const area = document.createElement("textarea");
    area.value = text;
    area.setAttribute("readonly", "");
    area.style.position = "fixed";
    area.style.opacity = "0";
    area.style.pointerEvents = "none";
    document.body.appendChild(area);
    area.select();
    const ok = document.execCommand("copy");
    document.body.removeChild(area);
    return ok;
  } catch {
    return false;
  }
}

type ActionButtonProps = {
  children: ReactNode;
  onClick: () => void;
  disabled?: boolean;
  /** The one action the card is about (solid). */
  primary?: boolean;
  /** For an action that replaces the key (outlined in amber). */
  warn?: boolean;
};

function ActionButton({ children, onClick, disabled, primary, warn }: ActionButtonProps) {
  const className = primary
    ? "bg-[var(--accent)] hover:bg-[var(--accent-hover)] text-white font-medium"
    : warn
      ? "border border-amber-400/50 text-amber-300 hover:bg-amber-400/10 font-medium"
      : "bg-[var(--bg-tertiary)] hover:bg-[var(--accent)]/20 text-[var(--text-primary)]";
  return (
    <button
      type="button"
      onClick={onClick}
      disabled={disabled}
      className={`px-3 py-1.5 rounded-lg text-xs transition-colors disabled:opacity-50 ${className}`}
    >
      {children}
    </button>
  );
}

/** Labels of the custom model fields (i18n keys), by setting name. */
const CUSTOM_FIELD_LABEL_KEYS: Record<string, string> = {
  ANTHROPIC_API_KEY: "settings.customFieldKey",
  ANTHROPIC_BASE_URL: "settings.customFieldBaseUrl",
  ANTHROPIC_MODEL: "settings.customFieldModel",
};

interface SettingsProps {
  engineStatuses: EngineStatus[] | null;
  onRefreshStatus: () => void;
  /** Open the engine-setup modal (install / detect-ready / one-click login). */
  onOpenSetup: () => void;
  /** Engines that are installed + ready; the Preferred Engine picker is limited to these. */
  readyEngineIds: AgentEngineId[];
  defaultEngine: AgentEngineId;
  onDefaultEngineChange: (engine: AgentEngineId) => void;
  theme: "dark" | "light";
  onThemeChange: (theme: "dark" | "light") => void;
  onClose: () => void;
  systemPrompt: string;
  onSystemPromptChange: (prompt: string) => void;
  engineModelConfigs: EngineModelConfigs;
  onEngineModelConfigChange: (
    engine: AgentEngineId,
    patch: Record<string, string | undefined>,
  ) => void;
  /** Clears the custom model: back to the automatically claimed gateway key. */
  onResetCustomModel: () => void;
  defaultWorkspacePath: string;
  onPickDefaultWorkspace: () => void;
  onResetDefaultWorkspace: () => void;
  vaultPath: string | null;
  onPickVault: () => void;
  onResetVault: () => void;
  defaultVaultPath: string | null;
  onBackfill: () => void;
  backfillStatus: string | null;
}

export default function Settings({
  engineStatuses,
  onRefreshStatus,
  onOpenSetup,
  readyEngineIds,
  defaultEngine,
  onDefaultEngineChange,
  theme,
  onThemeChange,
  onClose,
  systemPrompt,
  onSystemPromptChange,
  engineModelConfigs,
  onEngineModelConfigChange,
  onResetCustomModel,
  defaultWorkspacePath,
  onPickDefaultWorkspace,
  onResetDefaultWorkspace,
  vaultPath,
  onPickVault,
  onResetVault,
  defaultVaultPath,
  onBackfill,
  backfillStatus,
}: SettingsProps) {
  const { t } = useTranslation();
  const [_checking, setChecking] = useState(false);
  const fieldPlaceholder: Record<string, string> = {
    ANTHROPIC_API_KEY: "sk-ant-...",
    ANTHROPIC_BASE_URL: "https://api.anthropic.com",
    ANTHROPIC_MODEL: "claude-sonnet-4-6",
  };
  const [appVersion, setAppVersion] = useState("");
  const [customExpanded, setCustomExpanded] = useState(false);

  // --- AI service (the model gateway key) ---
  const gateway = useSyncExternalStore(subscribeGateway, gatewayStatus, gatewayStatus);
  const claiming = useSyncExternalStore(subscribeGateway, gatewayClaiming);
  /** The last quota reading, with the key (by mask) it was read for. It is
   *  only shown while that is still the key in use, so a reading for a key
   *  that was swapped in the meantime never shows up. */
  const [quotaReading, setQuotaReading] = useState<{
    keyMask: string;
    quota: GatewayQuota | null;
    error: string | null;
  } | null>(null);
  const [quotaLoading, setQuotaLoading] = useState(false);
  const [issuing, setIssuing] = useState(false);
  const [keyNote, setKeyNote] = useState<"copied" | "failed" | null>(null);
  const noteTimerRef = useRef<number | null>(null);
  /** Number of the latest quota request; an older answer is not shown. */
  const quotaSeqRef = useRef(0);

  useEffect(() => {
    getVersion().then(setAppVersion).catch(() => setAppVersion(""));
    return () => {
      if (noteTimerRef.current !== null) window.clearTimeout(noteTimerRef.current);
    };
  }, []);

  const builtinCfg = engineModelConfigs.builtin as Record<string, string | undefined>;
  const customActive = hasCustomModelConfig(builtinCfg);
  const fields = ENGINE_MODEL_FIELDS.builtin;
  const keyMask = gateway?.keyMask ?? null;
  const quota = keyMask !== null && quotaReading?.keyMask === keyMask ? quotaReading.quota : null;
  const quotaError = keyMask !== null && quotaReading?.keyMask === keyMask ? quotaReading.error : null;

  /** Ask the gateway how much quota the key has left. */
  const refreshQuota = useCallback(async () => {
    const seq = ++quotaSeqRef.current;
    const keyAtAsk = gatewayStatus()?.keyMask ?? null;
    if (keyAtAsk === null) return;
    setQuotaLoading(true);
    try {
      const reply = await fetchGatewayQuota();
      // The key was swapped while asking, or a newer request is on its way:
      // this answer is not what the card should show.
      if (seq !== quotaSeqRef.current) return;
      if (!reply) return;
      setQuotaReading(
        reply.ok && reply.quota
          ? { keyMask: keyAtAsk, quota: reply.quota, error: null }
          : { keyMask: keyAtAsk, quota: null, error: reply.error ?? "" },
      );
    } catch {
      // Keep the reading shown.
    } finally {
      if (seq === quotaSeqRef.current) setQuotaLoading(false);
    }
  }, []);

  // Opening Settings, and every time the key or the model source changes (a
  // new key, a custom model filled in or cleared): read the gateway state
  // once, and with a key its quota.
  useEffect(() => {
    let cancelled = false;
    void (async () => {
      const status = (await fetchGatewayStatus()) ?? gatewayStatus();
      if (cancelled || !status?.hasKey) return;
      await refreshQuota();
    })();
    return () => {
      cancelled = true;
    };
  }, [customActive, keyMask, refreshQuota]);

  /** Claim a key (`reissue` = another one, replacing the key in use). The
   *  card follows on its own: a new key re-reads the quota above. */
  const handleProvision = async (reissue: boolean) => {
    if (issuing) return;
    setIssuing(true);
    try {
      if (reissue) {
        await reissueGatewayModel();
      } else {
        await ensureGatewayModel({ force: true });
      }
    } finally {
      setIssuing(false);
    }
  };

  const handleCopyKey = async () => {
    // The plaintext key goes to the clipboard and is not kept anywhere else.
    const key = await readGatewayKeyForCopy();
    const ok = key ? await copyText(key) : false;
    setKeyNote(ok ? "copied" : "failed");
    if (noteTimerRef.current !== null) window.clearTimeout(noteTimerRef.current);
    noteTimerRef.current = window.setTimeout(() => {
      noteTimerRef.current = null;
      setKeyNote(null);
    }, 6000);
  };

  /** The portal is where the key logs you in: usage, top-up. */
  const handleOpenPortal = () => {
    const url = gateway?.portalUrl || GATEWAY_PORTAL_URL;
    void open(url).catch(() => {
      window.open(url, "_blank", "noopener,noreferrer");
    });
  };

  const handleRefresh = async () => {
    setChecking(true);
    await onRefreshStatus();
    setChecking(false);
  };

  // --- What the AI service card shows ---

  // Which model configuration is in use: the Rust backend decides (the custom
  // model wins over the gateway key), and reports it with the gateway state.
  const source = gateway?.activeSource ?? null;
  const customModel = builtinCfg.ANTHROPIC_MODEL?.trim() || "";

  // The key's figures: what the gateway just said, else what was recorded
  // when the key was claimed.
  const total = quota ? quota.quotaTokens : (gateway?.quotaTokens ?? null);
  const expiresAt = quota?.expiresAt ?? gateway?.expiresAt ?? null;
  const shownKeyMask = quota?.keyMask ?? keyMask;
  const remainingDays = daysRemaining(expiresAt);
  const expiryDate = formatIsoDate(expiresAt);
  const usedPct = quota ? quotaPercentUsed({ quotaTokens: quota.quotaTokens, used: quota.used }) : null;
  const exhausted = quota !== null && quota.quotaTokens !== null && (quota.remaining ?? 0) <= 0;
  const keyBroken = Boolean(quota?.disabled || quota?.expired || exhausted || gateway?.error);
  const remaining = quota && quota.quotaTokens === null ? null : (quota?.remaining ?? null);

  const badge = (() => {
    if (source === "custom") {
      return { dot: "bg-[var(--accent)]", label: t("settings.customModelActiveBadge"), tone: "text-[var(--accent)]" };
    }
    if (quota?.disabled) {
      return { dot: "bg-red-400", label: t("settings.aiDisabled"), tone: "text-red-400" };
    }
    if (quota?.expired || remainingDays === 0) {
      return { dot: "bg-amber-400", label: t("settings.aiExpired"), tone: "text-amber-400" };
    }
    if (exhausted) {
      return { dot: "bg-amber-400", label: t("settings.aiExhausted"), tone: "text-amber-400" };
    }
    if (gateway?.hasKey) {
      return { dot: "bg-green-400", label: t("settings.aiReady"), tone: "text-emerald-400" };
    }
    return { dot: "bg-amber-400", label: t("settings.aiNotReady"), tone: "text-amber-400" };
  })();

  const title = source === "custom" ? t("settings.aiCustomTitle") : t("settings.aiAutoTitle");
  const modelLine = source === "custom"
    ? customModel || t("settings.aiCustomDefaultModel")
    : (gateway?.model || "—");

  const quotaLine = quotaLoading && !quota
    ? t("settings.aiChecking")
    : quota && total === null
      ? t("settings.aiUnlimited")
      : remaining !== null
        ? t("settings.aiRemaining", { count: formatTokens(remaining) })
        : total !== null
          ? t("settings.aiRemaining", { count: formatTokens(total) })
          : quotaError
            ? t("settings.aiUnknown")
            : t("settings.aiChecking");

  return (
    <div className="settings-enter flex flex-col flex-1 min-h-0 bg-[var(--bg-secondary)]">
        {/* Header */}
        <div
          className="shrink-0 flex items-center justify-between px-5 py-4 border-b border-[var(--border-color)]"
        >
          <h2 className="text-base font-semibold text-[var(--text-primary)]">
            Settings
          </h2>
          <button
            onClick={onClose}
            className="p-1.5 rounded-lg hover:bg-[var(--bg-tertiary)] text-[var(--text-secondary)] transition-colors"
          >
            <svg
              width="18"
              height="18"
              viewBox="0 0 18 18"
              fill="currentColor"
            >
              <path d="M4 4L14 14M14 4L4 14" stroke="currentColor" strokeWidth="2" strokeLinecap="round" fill="none" />
            </svg>
          </button>
        </div>

        <div className="flex-1 overflow-y-auto p-5 space-y-6">
          {/* Agent engines */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              Agent Engines
            </h3>
            <div className="space-y-3">
              {engineStatuses ? (
                engineStatuses.map((status) => {
                  const ready = status.available && status.auth_state === "ready";
                  const label = !status.available
                    ? "Not installed"
                    : ready
                      ? "Ready"
                      : status.auth_state === "unknown"
                        ? "Checking…"
                        : "Not ready";
                  const dot = !status.available
                    ? "bg-red-400"
                    : ready
                      ? "bg-green-400"
                      : "bg-amber-400";
                  return (
                    <div
                      key={status.id}
                      className="flex items-center justify-between bg-[var(--bg-primary)] rounded-xl px-4 py-3 border border-[var(--border-color)]"
                    >
                      <div className="flex items-center gap-2 min-w-0">
                        <div className={`w-2.5 h-2.5 rounded-full shrink-0 ${dot}`} />
                        <span className="text-sm font-medium text-[var(--text-primary)] truncate">
                          {status.display_name}
                        </span>
                      </div>
                      <span
                        className={`text-xs shrink-0 ${
                          ready ? "text-emerald-400" : "text-[var(--text-secondary)]"
                        }`}
                      >
                        {label}
                      </span>
                    </div>
                  );
                })
              ) : (
                <p className="text-sm text-[var(--text-secondary)]">Checking...</p>
              )}
              <div className="flex gap-2">
                <button
                  onClick={onOpenSetup}
                  className="px-3 py-1.5 rounded-lg bg-[var(--accent)] hover:bg-[var(--accent-hover)] text-white text-xs font-medium transition-colors"
                >
                  Configure
                </button>
                <button
                  onClick={handleRefresh}
                  disabled={_checking}
                  className="px-3 py-1.5 rounded-lg bg-[var(--bg-tertiary)] hover:bg-[var(--accent)]/20 text-xs text-[var(--text-primary)] transition-colors disabled:opacity-50"
                >
                  {_checking ? "Checking..." : "Refresh"}
                </button>
              </div>
            </div>
          </section>

          {/* AI service: where the model comes from and how the key is doing.
              The key itself never gets here — only its mask; "copy key" hands
              the plaintext straight to the clipboard. */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              {t("settings.aiService")}
            </h3>
            <div
              className="bg-[var(--bg-primary)] rounded-xl border border-[var(--border-color)] p-4 space-y-3"
              data-model-source={source ?? "unknown"}
            >
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2.5 min-w-0">
                  <span className={`w-2.5 h-2.5 rounded-full shrink-0 ${badge.dot}`} />
                  <div className="min-w-0">
                    <p className="text-sm font-medium text-[var(--text-primary)] truncate">{title}</p>
                    <p className="text-xs text-[var(--text-secondary)] truncate font-mono">{modelLine}</p>
                  </div>
                </div>
                <span className={`text-xs font-medium shrink-0 ${badge.tone}`}>{badge.label}</span>
              </div>

              {source === "custom" && (
                <p className="text-xs leading-relaxed text-[var(--text-secondary)]">
                  {t("settings.aiCustomHint")}
                </p>
              )}

              {gateway?.hasKey ? (
                <div className="space-y-3 pt-3 border-t border-[var(--border-color)]">
                  {/* Quota */}
                  <div className="space-y-1.5">
                    <div className="flex items-baseline justify-between gap-2">
                      <span className="text-base font-semibold tracking-tight text-[var(--text-primary)]">
                        {quotaLine}
                      </span>
                      {quota && total !== null && (
                        <span className="text-[11px] text-[var(--text-secondary)] font-mono">
                          {t("settings.aiUsedOf", {
                            used: formatTokens(quota.used),
                            total: formatTokens(total),
                          })}
                        </span>
                      )}
                    </div>

                    {usedPct !== null && (
                      <div
                        className="h-1.5 w-full rounded-full bg-[var(--bg-tertiary)] overflow-hidden"
                        role="progressbar"
                        aria-valuemin={0}
                        aria-valuemax={100}
                        aria-valuenow={usedPct}
                      >
                        <div
                          className={`h-full rounded-full transition-all duration-300 ${
                            usedPct >= 95 ? "bg-amber-400" : "bg-[var(--accent)]"
                          }`}
                          style={{ width: `${Math.max(usedPct, 1)}%` }}
                        />
                      </div>
                    )}

                    <div className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1 text-[11px] text-[var(--text-secondary)]">
                      <span>
                        {expiryDate
                          ? remainingDays === 0
                            ? t("settings.aiExpiredOn", { date: expiryDate })
                            : t("settings.aiExpiresOn", { date: expiryDate })
                          : t("settings.aiNoExpiry")}
                      </span>
                      {shownKeyMask && <code className="opacity-75 font-mono">{shownKeyMask}</code>}
                    </div>
                  </div>

                  {quotaError && (
                    <p className="text-xs text-amber-400 leading-relaxed" role="status">
                      {t("settings.aiQuotaError", { reason: quotaError })}
                    </p>
                  )}
                  {gateway.error && (
                    <p className="text-xs text-amber-400 leading-relaxed" role="status">
                      {t("settings.aiClaimError", { reason: gateway.error })}
                    </p>
                  )}
                  {keyNote && (
                    <p
                      className={`text-xs leading-relaxed ${
                        keyNote === "copied" ? "text-emerald-400" : "text-amber-400"
                      }`}
                      role="status"
                    >
                      {keyNote === "copied" ? t("settings.aiCopied") : t("settings.aiCopyFailed")}
                    </p>
                  )}

                  <div className="flex flex-wrap gap-2">
                    <ActionButton primary onClick={handleOpenPortal}>
                      {t("settings.aiPortal")}
                    </ActionButton>
                    <ActionButton onClick={() => void handleCopyKey()}>
                      {t("settings.aiCopyKey")}
                    </ActionButton>
                    <ActionButton disabled={quotaLoading} onClick={() => void refreshQuota()}>
                      {quotaLoading ? t("common.loading") : t("common.refresh")}
                    </ActionButton>
                    {/* Only when this key cannot be fixed any other way: every
                        new key counts against the gateway's daily allowance. */}
                    {keyBroken && (
                      <ActionButton warn disabled={issuing} onClick={() => void handleProvision(true)}>
                        {issuing ? t("settings.aiWorking") : t("settings.aiReissue")}
                      </ActionButton>
                    )}
                  </div>

                  <p className="text-[11px] leading-relaxed text-[var(--text-secondary)]">
                    {t("settings.aiPortalHint")}
                  </p>
                </div>
              ) : (
                // No key on this device. Nothing to show while the user's own
                // model is in use: that one works without the gateway.
                source !== "custom" && (
                  <div className="space-y-3 pt-3 border-t border-[var(--border-color)]">
                    <p className="text-xs leading-relaxed text-[var(--text-secondary)]" role="status">
                      {gateway?.error
                        ? t("settings.aiProvisionFailed", { reason: gateway.error })
                        : t("settings.aiAutoHint")}
                    </p>
                    <ActionButton
                      primary
                      disabled={issuing || claiming}
                      onClick={() => void handleProvision(false)}
                    >
                      {issuing || claiming
                        ? t("settings.aiWorking")
                        : gateway?.error
                          ? t("settings.aiRetry")
                          : t("settings.aiGetKey")}
                    </ActionButton>
                  </div>
                )
              )}
            </div>
          </section>

          {/* Custom model (collapsed by default): filling in any field switches
              to the user's own model; clearing them returns to automatic. */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              {t("settings.customModel")}
            </h3>
            <div className="bg-[var(--bg-primary)] rounded-xl border border-[var(--border-color)] overflow-hidden">
              <button
                type="button"
                onClick={() => setCustomExpanded((prev) => !prev)}
                aria-expanded={customExpanded}
                className="w-full flex items-center justify-between px-4 py-3 text-left hover:bg-[var(--bg-tertiary)]/40 transition-colors"
              >
                <span className="text-sm font-medium text-[var(--text-primary)]">
                  {t("settings.customModelTitle")}
                </span>
                <span className="flex items-center gap-2 shrink-0">
                  {customActive && (
                    <span className="text-[11px] font-medium px-2 py-0.5 rounded-full bg-[var(--accent)]/15 text-[var(--accent)]">
                      {t("settings.customModelActiveBadge")}
                    </span>
                  )}
                  <svg
                    width="14"
                    height="14"
                    viewBox="0 0 14 14"
                    fill="none"
                    className={`shrink-0 text-[var(--text-secondary)] transition-transform ${
                      customExpanded ? "rotate-180" : ""
                    }`}
                  >
                    <path
                      d="M3 5l4 4 4-4"
                      stroke="currentColor"
                      strokeWidth="1.5"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    />
                  </svg>
                </span>
              </button>

              {customExpanded && (
                <div className="px-4 pb-4 space-y-3 border-t border-[var(--border-color)]">
                  <p className="text-xs leading-relaxed text-[var(--text-secondary)] pt-3">
                    {t("settings.customModelHint")}
                  </p>
                  {fields.map(({ key, label: fieldLabel, secret }) => (
                    <div key={key}>
                      <label
                        className="block text-xs text-[var(--text-secondary)] mb-1"
                        htmlFor={`custom-model-${key}`}
                      >
                        {CUSTOM_FIELD_LABEL_KEYS[key] ? t(CUSTOM_FIELD_LABEL_KEYS[key]) : fieldLabel}{" "}
                        <code className="text-[10px] opacity-60">{key}</code>
                      </label>
                      <input
                        id={`custom-model-${key}`}
                        type={secret ? "password" : "text"}
                        autoComplete="off"
                        value={builtinCfg[key] ?? ""}
                        onChange={(e) =>
                          onEngineModelConfigChange("builtin", {
                            [key]: e.target.value || undefined,
                          })
                        }
                        placeholder={fieldPlaceholder[key] ?? `$${key}`}
                        className="w-full bg-[var(--bg-secondary)] border border-[var(--border-color)] rounded-lg px-3 py-2 text-sm text-[var(--text-primary)] placeholder-[var(--text-secondary)] outline-none focus:border-[var(--accent)] transition-colors font-mono"
                      />
                    </div>
                  ))}
                  {customActive && (
                    <ActionButton onClick={onResetCustomModel}>
                      {t("settings.customModelReset")}
                    </ActionButton>
                  )}
                </div>
              )}
            </div>
          </section>

          {/* Preferred engine for new sessions */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              Preferred Engine
            </h3>
            <select
              value={defaultEngine}
              onChange={(e) => onDefaultEngineChange(e.target.value as AgentEngineId)}
              className="w-full text-sm rounded-xl px-3 py-2 bg-[var(--bg-primary)] border border-[var(--border-color)] text-[var(--text-primary)]"
            >
              {AGENT_ENGINES.filter((e) => readyEngineIds.includes(e.id)).map((e) => (
                <option key={e.id} value={e.id}>
                  {e.label}
                </option>
              ))}
            </select>
            <p className="text-xs text-[var(--text-secondary)] mt-2">
              New sessions use this engine. Existing sessions keep their bound engine.
            </p>
          </section>

          {/* Working directory */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              Working Directory
            </h3>
            <div className="bg-[var(--bg-primary)] rounded-xl p-4 border border-[var(--border-color)]">
              <p className="text-xs text-[var(--text-secondary)] break-all font-mono mb-3">
                {defaultWorkspacePath || "—"}
              </p>
              <div className="flex gap-2">
                <button
                  onClick={onPickDefaultWorkspace}
                  className="px-3 py-1.5 rounded-lg bg-[var(--bg-tertiary)] hover:bg-[var(--accent)]/20 text-xs text-[var(--text-primary)] transition-colors"
                >
                  Change…
                </button>
                <button
                  onClick={onResetDefaultWorkspace}
                  className="px-3 py-1.5 rounded-lg bg-[var(--bg-primary)] hover:bg-[var(--bg-tertiary)] text-xs text-[var(--text-secondary)] border border-[var(--border-color)] transition-colors"
                >
                  Reset to ~/.pixie
                </button>
              </div>
            </div>
            <p className="text-xs text-[var(--text-secondary)] mt-2">
              The folder Pixie uses when none is selected. Applied on a fresh start with no
              workspaces added — existing workspaces are not changed.
            </p>
          </section>

          {/* Knowledge Base */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              Knowledge Base
            </h3>
            <div className="bg-[var(--bg-primary)] rounded-xl p-4 border border-[var(--border-color)]">
              <p className="text-xs text-[var(--text-secondary)] break-all font-mono mb-3">
                {vaultPath || defaultVaultPath || "—"}
              </p>
              <div className="flex gap-2 flex-wrap">
                <button
                  onClick={onPickVault}
                  className="px-3 py-1.5 rounded-lg bg-[var(--bg-tertiary)] hover:bg-[var(--accent)]/20 text-xs text-[var(--text-primary)] transition-colors"
                >
                  Change…
                </button>
                {vaultPath && (
                  <button
                    onClick={onResetVault}
                    className="px-3 py-1.5 rounded-lg bg-[var(--bg-primary)] hover:bg-[var(--bg-tertiary)] text-xs text-[var(--text-secondary)] border border-[var(--border-color)] transition-colors"
                  >
                    Reset
                  </button>
                )}
                <button
                  onClick={onBackfill}
                  className="px-3 py-1.5 rounded-lg bg-[var(--bg-tertiary)] hover:bg-[var(--accent)]/20 text-xs text-[var(--text-primary)] transition-colors"
                >
                  Backfill History
                </button>
              </div>
              {backfillStatus && (
                <p className="text-xs text-[var(--accent)] mt-2">{backfillStatus}</p>
              )}
            </div>
            <p className="text-xs text-[var(--text-secondary)] mt-2">
              {vaultPath
                ? "Conversation notes are saved to the Pixie/ subdirectory of this folder. Open it with Obsidian or any markdown viewer."
                : defaultVaultPath
                  ? "Using default location. Set a custom folder to manage notes with your preferred tools."
                  : "Set a folder to enable knowledge base features."}
            </p>
          </section>

          {/* Theme */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              {t('settings.theme')}
            </h3>
            <div className="flex gap-2">
              <button
                onClick={() => onThemeChange("dark")}
                className={`flex-1 py-2 px-3 rounded-lg text-sm font-medium transition-colors ${
                  theme === "dark"
                    ? "bg-[var(--accent)] text-white"
                    : "bg-[var(--bg-primary)] text-[var(--text-secondary)] border border-[var(--border-color)]"
                }`}
              >
                {t('settings.dark')}
              </button>
              <button
                onClick={() => onThemeChange("light")}
                className={`flex-1 py-2 px-3 rounded-lg text-sm font-medium transition-colors ${
                  theme === "light"
                    ? "bg-[var(--accent)] text-white"
                    : "bg-[var(--bg-primary)] text-[var(--text-secondary)] border border-[var(--border-color)]"
                }`}
              >
                {t('settings.light')}
              </button>
            </div>
          </section>

          {/* Language */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              {t('language.title')}
            </h3>
            <LanguageSelector className="w-full" />
            <p className="text-xs text-[var(--text-secondary)] mt-2">
              {t('language.select')}
            </p>
          </section>

          {/* System Prompt */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              System Prompt
            </h3>
            <textarea
              value={systemPrompt}
              onChange={(e) => onSystemPromptChange(e.target.value)}
              placeholder="Enter a system prompt for the agent..."
              rows={4}
              className="w-full bg-[var(--bg-primary)] border border-[var(--border-color)] rounded-xl px-4 py-3 text-sm text-[var(--text-primary)] placeholder-[var(--text-secondary)] resize-none outline-none focus:border-[var(--accent)] transition-colors"
            />
          </section>

          {/* About */}
          <section>
            <h3 className="text-sm font-semibold text-[var(--text-primary)] mb-3">
              About
            </h3>
            <div className="bg-[var(--bg-primary)] rounded-xl p-4 border border-[var(--border-color)] space-y-1">
              <div className="flex items-center gap-2">
                <img src={iconUrl} alt="Pixie" className="w-8 h-8 rounded-lg" />
                <p className="text-sm text-[var(--text-primary)]">Pixie</p>
              </div>
              <p className="text-xs text-[var(--text-secondary)]">
                A general-purpose AI agent workspace for Android.
              </p>
              <p className="text-xs text-[var(--text-secondary)]">
                Built with Tauri v2 + React + TypeScript
              </p>
              <p className="text-xs text-[var(--text-secondary)]">
                Version: {appVersion || "0.1.1"}
              </p>

            </div>
          </section>
        </div>
    </div>
  );
}
