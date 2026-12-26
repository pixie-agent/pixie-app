import { useCallback, useEffect, useRef, useState, useSyncExternalStore, type ReactNode } from "react";
import { getVersion } from "@tauri-apps/api/app";
import { open } from "@tauri-apps/plugin-shell";
import { useTranslation } from "react-i18next";
import type { EngineModelConfigs } from "../types";
import { ENGINE_MODEL_FIELDS } from "../types";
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
import type { ThemeSetting } from "../lib/storage";
import { SUPPORTED_LANGUAGES, LANGUAGE_NAMES } from "../i18n";
import i18n from "../i18n";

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

function Badge({ tone, children }: { tone: "ok" | "warn" | "bad" | "accent"; children: ReactNode }) {
  const style =
    tone === "ok"
      ? { background: "var(--success-weak)", color: "var(--success)" }
      : tone === "warn"
        ? { background: "var(--warning-weak)", color: "var(--warning)" }
        : tone === "bad"
          ? { background: "var(--danger-weak)", color: "var(--danger)" }
          : { background: "var(--accent-weak)", color: "var(--accent)" };
  return (
    <span className="sh-badge" style={style}>
      {children}
    </span>
  );
}

const CUSTOM_FIELD_LABEL_KEYS: Record<string, string> = {
  ANTHROPIC_API_KEY: "ai.fieldKey",
  ANTHROPIC_BASE_URL: "ai.fieldBaseUrl",
  ANTHROPIC_MODEL: "ai.fieldModel",
};

const FIELD_PLACEHOLDER: Record<string, string> = {
  ANTHROPIC_API_KEY: "sk-ant-...",
  ANTHROPIC_BASE_URL: "https://api.anthropic.com",
  ANTHROPIC_MODEL: "claude-sonnet-4-6",
};

interface SettingsProps {
  theme: ThemeSetting;
  onThemeChange: (theme: ThemeSetting) => void;
  onClose: () => void;
  systemPrompt: string;
  onSystemPromptChange: (prompt: string) => void;
  engineModelConfigs: EngineModelConfigs;
  onEngineModelConfigChange: (
    engine: keyof EngineModelConfigs,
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
  onOpenTasks: () => void;
}

export default function Settings({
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
  onOpenTasks,
}: SettingsProps) {
  const { t } = useTranslation();
  const [page, setPage] = useState<"root" | "ai">("root");
  const [appVersion, setAppVersion] = useState("");
  const [styleOpen, setStyleOpen] = useState(false);
  const [kbOpen, setKbOpen] = useState(false);
  const [folderOpen, setFolderOpen] = useState(false);
  const [customExpanded, setCustomExpanded] = useState(false);
  const [lang, setLang] = useState(() => (localStorage.getItem("i18nextLng") ? i18n.language : "system"));

  useEffect(() => {
    getVersion().then(setAppVersion).catch(() => setAppVersion(""));
  }, []);

  // --- AI service (the model gateway key) ---
  const gateway = useSyncExternalStore(subscribeGateway, gatewayStatus, gatewayStatus);
  const claiming = useSyncExternalStore(subscribeGateway, gatewayClaiming);
  const [quotaReading, setQuotaReading] = useState<{
    keyMask: string;
    quota: GatewayQuota | null;
    error: string | null;
  } | null>(null);
  const [quotaLoading, setQuotaLoading] = useState(false);
  const [issuing, setIssuing] = useState(false);
  const [keyNote, setKeyNote] = useState<"copied" | "failed" | null>(null);
  const noteTimerRef = useRef<number | null>(null);
  const quotaSeqRef = useRef(0);

  const builtinCfg = engineModelConfigs.builtin as Record<string, string | undefined>;
  const customActive = hasCustomModelConfig(builtinCfg);
  const fields = ENGINE_MODEL_FIELDS.builtin;
  const keyMask = gateway?.keyMask ?? null;
  const quota = keyMask !== null && quotaReading?.keyMask === keyMask ? quotaReading.quota : null;
  const quotaError = keyMask !== null && quotaReading?.keyMask === keyMask ? quotaReading.error : null;

  const refreshQuota = useCallback(async () => {
    const seq = ++quotaSeqRef.current;
    const keyAtAsk = gatewayStatus()?.keyMask ?? null;
    if (keyAtAsk === null) return;
    setQuotaLoading(true);
    try {
      const reply = await fetchGatewayQuota();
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

  // Every time the key or the model source changes: read the gateway state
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

  useEffect(() => {
    return () => {
      if (noteTimerRef.current !== null) window.clearTimeout(noteTimerRef.current);
    };
  }, []);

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
    const key = await readGatewayKeyForCopy();
    const ok = key ? await copyText(key) : false;
    setKeyNote(ok ? "copied" : "failed");
    if (noteTimerRef.current !== null) window.clearTimeout(noteTimerRef.current);
    noteTimerRef.current = window.setTimeout(() => {
      noteTimerRef.current = null;
      setKeyNote(null);
    }, 6000);
  };

  const handleOpenPortal = () => {
    const url = gateway?.portalUrl || GATEWAY_PORTAL_URL;
    void open(url).catch(() => {
      window.open(url, "_blank", "noopener,noreferrer");
    });
  };

  // --- AI service card figures ---
  const source = gateway?.activeSource ?? null;
  const customModel = builtinCfg.ANTHROPIC_MODEL?.trim() || "";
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
      return { tone: "accent" as const, label: t("ai.customActive") };
    }
    if (quota?.disabled) return { tone: "bad" as const, label: t("ai.disabled") };
    if (quota?.expired || remainingDays === 0)
      return { tone: "warn" as const, label: t("ai.expired") };
    if (exhausted) return { tone: "warn" as const, label: t("ai.exhausted") };
    if (gateway?.hasKey) return { tone: "ok" as const, label: t("ai.ready") };
    return { tone: "warn" as const, label: t("ai.notReady") };
  })();

  const title = source === "custom" ? t("ai.customTitle") : t("ai.autoTitle");
  const modelLine =
    source === "custom"
      ? customModel || t("ai.fieldModel")
      : (gateway?.model || "—");

  const quotaLine = quotaLoading && !quota
    ? t("ai.checking")
    : quota && total === null
      ? t("ai.unlimited")
      : remaining !== null
        ? t("ai.remaining", { count: formatTokens(remaining) })
        : total !== null
          ? t("ai.remaining", { count: formatTokens(total) })
          : quotaError
            ? t("ai.unknown")
            : t("ai.checking");

  const pickLanguage = (code: string) => {
    if (code === "system") {
      localStorage.removeItem("i18nextLng");
      void i18n.changeLanguage();
    } else {
      void i18n.changeLanguage(code);
    }
    setLang(code);
  };

  // ------------------------------------------------------------------
  // AI service sub-page
  // ------------------------------------------------------------------
  if (page === "ai") {
    return (
      <div className="page" style={{ flex: 1, overflowY: "auto" }}>
        <div className="page-head">
          <button className="page-back" onClick={() => setPage("root")} aria-label={t("common.back")}>
            ←
          </button>
          {t("ai.service")}
        </div>

        <div className="setting-hero" style={{ cursor: "default" }}>
          <div className="sh-name">
            ⚡ {title}
            <Badge tone={badge.tone}>{badge.label}</Badge>
          </div>
          <div className="sh-sub" style={{ fontFamily: "ui-monospace, Menlo, monospace" }}>
            {modelLine}
          </div>

          {gateway?.hasKey ? (
            <>
              <div style={{ marginTop: 14 }}>
                <div className="qbig">
                  {quotaLine}
                  {quota && total !== null && (
                    <span className="qunit">
                      {t("ai.usedOf", { used: formatTokens(quota.used), total: formatTokens(total) })}
                    </span>
                  )}
                </div>
                {usedPct !== null && (
                  <div className="qbar" role="progressbar" aria-valuenow={usedPct}>
                    <div
                      className={usedPct >= 95 ? "warn" : ""}
                      style={{ width: `${Math.max(usedPct, 1)}%` }}
                    />
                  </div>
                )}
                <div
                  style={{
                    display: "flex",
                    justifyContent: "space-between",
                    fontSize: 11,
                    color: "var(--text-3)",
                    flexWrap: "wrap",
                    gap: 4,
                  }}
                >
                  <span>
                    {expiryDate
                      ? remainingDays === 0
                        ? t("ai.expiredOn", { date: expiryDate })
                        : t("ai.expiresOn", { date: expiryDate })
                      : t("ai.noExpiry")}
                  </span>
                  {shownKeyMask && <code>{shownKeyMask}</code>}
                </div>
              </div>
            </>
          ) : (
            source !== "custom" && (
              <div style={{ marginTop: 10 }}>
                <div className="sh-sub" role="status">
                  {gateway?.error
                    ? t("ai.claimFailed", { reason: gateway.error })
                    : t("ai.autoHint")}
                </div>
              </div>
            )
          )}

          {quotaError && (
            <div className="sh-sub" role="status" style={{ color: "var(--warning)" }}>
              {t("ai.quotaError", { reason: quotaError })}
            </div>
          )}
          {gateway?.error ? (
            <div className="sh-sub" role="status" style={{ color: "var(--warning)" }}>
              {t("ai.claimFailed", { reason: gateway.error })}
            </div>
          ) : null}
          {keyNote && (
            <div
              className="sh-sub"
              role="status"
              style={{ color: keyNote === "copied" ? "var(--success)" : "var(--warning)" }}
            >
              {keyNote === "copied" ? t("ai.copied") : t("ai.copyFailed")}
            </div>
          )}

          {gateway?.hasKey ? (
            <div className="ai-btns">
              <button className="btn btn-primary" onClick={handleOpenPortal}>
                {t("ai.managePortal")}
              </button>
              <button className="btn btn-ghost" onClick={() => void handleCopyKey()}>
                {t("ai.copyKey")}
              </button>
              <button
                className="btn btn-ghost"
                disabled={quotaLoading}
                onClick={() => void refreshQuota()}
              >
                {quotaLoading ? t("common.loading") : t("ai.refresh")}
              </button>
              {keyBroken && (
                <button
                  className="btn btn-ghost"
                  disabled={issuing}
                  onClick={() => void handleProvision(true)}
                  style={{ color: "var(--warning)" }}
                >
                  {issuing ? t("ai.working") : t("ai.newKey")}
                </button>
              )}
            </div>
          ) : (
            source !== "custom" && (
              <div className="ai-btns">
                <button
                  className="btn btn-primary"
                  disabled={issuing || claiming}
                  onClick={() => void handleProvision(false)}
                >
                  {issuing || claiming
                    ? t("ai.working")
                    : gateway?.error
                      ? t("common.retry")
                      : t("ai.autoTitle")}
                </button>
              </div>
            )
          )}
        </div>

        {/* Custom model (collapsed card) */}
        <div className="custom-card" style={{ marginTop: 16 }}>
          <button
            type="button"
            className="custom-card-head"
            onClick={() => setCustomExpanded((v) => !v)}
            aria-expanded={customExpanded}
          >
            <span>{t("ai.customTitle")}</span>
            <span style={{ display: "flex", alignItems: "center", gap: 8 }}>
              {customActive && <Badge tone="accent">{t("ai.customActive")}</Badge>}
              <span style={{ color: "var(--text-3)", fontSize: 12 }}>
                {customExpanded ? "▾" : "▸"}
              </span>
            </span>
          </button>
          {customExpanded && (
            <div className="custom-card-body">
              <p className="sh-sub" style={{ marginBottom: 12 }}>
                {t("ai.customHint")}
              </p>
              {fields.map(({ key, label: fieldLabel, secret }) => (
                <div key={key} className="cfield">
                  <label htmlFor={`custom-model-${key}`}>
                    {CUSTOM_FIELD_LABEL_KEYS[key] ? t(CUSTOM_FIELD_LABEL_KEYS[key]) : fieldLabel}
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
                    placeholder={FIELD_PLACEHOLDER[key] ?? `$${key}`}
                  />
                </div>
              ))}
              {customActive && (
                <button className="btn btn-ghost btn-sm" onClick={onResetCustomModel}>
                  {t("ai.customReset")}
                </button>
              )}
            </div>
          )}
        </div>
      </div>
    );
  }

  // ------------------------------------------------------------------
  // Settings root: AI service hero + 6 groups
  // ------------------------------------------------------------------
  return (
    <div className="page" style={{ flex: 1, overflowY: "auto" }}>
      <div className="page-head">
        <button className="page-back" onClick={onClose} aria-label={t("common.back")}>
          ←
        </button>
        {t("settings.title")}
      </div>

      {/* AI service hero */}
      <div className="setting-hero" onClick={() => setPage("ai")}>
        <div className="sh-name">
          ⚡ {t("ai.service")}
          <Badge tone={badge.tone}>{badge.label}</Badge>
        </div>
        <div className="sh-sub">
          {source === "custom" ? t("ai.customTitle") : t("ai.autoTitle")} · {modelLine}
        </div>
      </div>

      <div className="seclabel">{t("settings.groupChat")}</div>
      <div className="row-group">
        <button className="srow" onClick={() => setStyleOpen((v) => !v)}>
          <span className="si">💬</span>
          <span className="slabel">{t("settings.chatStyle")}</span>
          <span className="chevron">{styleOpen ? "▾" : "▸"}</span>
        </button>
        {styleOpen && (
          <div style={{ padding: "12px 16px 16px", background: "var(--surface)" }}>
            <div className="cfield">
              <label>{t("settings.systemPrompt")}</label>
              <textarea
                value={systemPrompt}
                onChange={(e) => onSystemPromptChange(e.target.value)}
                placeholder={t("settings.systemPromptPlaceholder")}
                rows={4}
              />
            </div>
          </div>
        )}
        <button className="srow" onClick={() => setKbOpen((v) => !v)}>
          <span className="si">🗂</span>
          <span className="slabel">{t("settings.kb")}</span>
          <span className="svalue">{vaultPath || defaultVaultPath || ""}</span>
          <span className="chevron">{kbOpen ? "▾" : "▸"}</span>
        </button>
        {kbOpen && (
          <div style={{ padding: "12px 16px 16px", background: "var(--surface)" }}>
            <p className="sh-sub" style={{ marginBottom: 10 }}>
              {t("settings.kbHint")}
            </p>
            <div style={{ display: "flex", flexWrap: "wrap", gap: 8 }}>
              <button className="btn btn-ghost btn-sm" onClick={onPickVault}>
                {t("settings.folderChange")}
              </button>
              {vaultPath && (
                <button className="btn btn-ghost btn-sm" onClick={onResetVault}>
                  {t("settings.folderReset")}
                </button>
              )}
              <button className="btn btn-ghost btn-sm" onClick={onBackfill}>
                {t("settings.kbBackfill")}
              </button>
            </div>
            {backfillStatus && (
              <p className="sh-sub" style={{ color: "var(--accent)", marginTop: 8 }}>
                {backfillStatus}
              </p>
            )}
          </div>
        )}
        <button className="srow" onClick={onOpenTasks}>
          <span className="si">⏰</span>
          <span className="slabel">{t("settings.tasksRow")}</span>
          <span className="chevron">▸</span>
        </button>
      </div>

      <div className="seclabel">{t("settings.groupGeneral")}</div>
      <div className="row-group">
        <button className="srow" onClick={() => setFolderOpen((v) => !v)}>
          <span className="si">📁</span>
          <span className="slabel">{t("settings.folder")}</span>
          <span className="chevron">{folderOpen ? "▾" : "▸"}</span>
        </button>
        {folderOpen && (
          <div style={{ padding: "12px 16px 16px", background: "var(--surface)" }}>
            <p className="sh-sub" style={{ marginBottom: 10 }}>
              {t("settings.folderHint")}
            </p>
            <p
              className="sh-sub"
              style={{ fontFamily: "ui-monospace, Menlo, monospace", marginBottom: 10 }}
            >
              {defaultWorkspacePath || "—"}
            </p>
            <div style={{ display: "flex", flexWrap: "wrap", gap: 8 }}>
              <button className="btn btn-ghost btn-sm" onClick={onPickDefaultWorkspace}>
                {t("settings.folderChange")}
              </button>
              <button className="btn btn-ghost btn-sm" onClick={onResetDefaultWorkspace}>
                {t("settings.folderReset")}
              </button>
            </div>
          </div>
        )}
        <div className="srow" style={{ cursor: "default" }}>
          <span className="si">🎨</span>
          <span className="slabel">{t("settings.appearance")}</span>
          <span style={{ display: "flex", gap: 6 }}>
            {(["system", "dark", "light"] as ThemeSetting[]).map((v) => (
              <button
                key={v}
                onClick={() => onThemeChange(v)}
                style={{
                  height: 32,
                  padding: "0 12px",
                  borderRadius: 10,
                  border: "1px solid " + (theme === v ? "var(--accent)" : "var(--border)"),
                  background: theme === v ? "var(--accent-weak)" : "transparent",
                  color: theme === v ? "var(--accent)" : "var(--text-2)",
                  fontSize: 12.5,
                  cursor: "pointer",
                }}
              >
                {t(`settings.theme${v.charAt(0).toUpperCase() + v.slice(1)}`)}
              </button>
            ))}
          </span>
        </div>
        <div className="srow" style={{ cursor: "default" }}>
          <span className="si">🌐</span>
          <span className="slabel">{t("settings.language")}</span>
          <select
            value={lang}
            onChange={(e) => pickLanguage(e.target.value)}
            style={{
              background: "var(--surface-2)",
              border: "1px solid var(--border)",
              borderRadius: 10,
              padding: "6px 10px",
              fontSize: 13,
              outline: "none",
              maxWidth: 160,
            }}
          >
            <option value="system">{t("language.followSystem")}</option>
            {SUPPORTED_LANGUAGES.map((l) => (
              <option key={l.code} value={l.code}>
                {LANGUAGE_NAMES[l.code]}
              </option>
            ))}
          </select>
        </div>
      </div>

      <div className="seclabel">{t("settings.groupAbout")}</div>
      <div className="row-group">
        <div className="srow" style={{ cursor: "default" }}>
          <img src={iconUrl} alt="Pixie" style={{ width: 28, height: 28, borderRadius: 8 }} />
          <span className="slabel" style={{ fontWeight: 600 }}>
            Pixie
          </span>
          <span className="svalue">
            {t("settings.version")} {appVersion || "0.1.0"}
          </span>
        </div>
        <div className="srow" style={{ cursor: "default", minHeight: 40 }}>
          <span className="svalue" style={{ maxWidth: "100%" }}>
            {t("settings.builtWith")}
          </span>
        </div>
      </div>
    </div>
  );
}
