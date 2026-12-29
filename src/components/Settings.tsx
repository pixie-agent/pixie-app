import { useEffect, useState } from "react";
import { getVersion } from "@tauri-apps/api/app";
import { useTranslation } from "react-i18next";
import type { ThemeSetting } from "../lib/storage";
import {
  androidGenerationBridge,
  isNotificationPermissionGranted,
  openNotificationSettings,
} from "../lib/generationTracking";
import { SUPPORTED_LANGUAGES, LANGUAGE_NAMES } from "../i18n";
import i18n from "../i18n";

// Brand mark — same art as the app/README icon.
const iconUrl = new URL("../assets/icon.svg", import.meta.url).href;

interface SettingsProps {
  theme: ThemeSetting;
  onThemeChange: (theme: ThemeSetting) => void;
  onClose: () => void;
  systemPrompt: string;
  onSystemPromptChange: (prompt: string) => void;
  onOpenTasks: () => void;
}

export default function Settings({
  theme,
  onThemeChange,
  onClose,
  systemPrompt,
  onSystemPromptChange,
  onOpenTasks,
}: SettingsProps) {
  const { t } = useTranslation();
  const [appVersion, setAppVersion] = useState("");
  const [styleOpen, setStyleOpen] = useState(false);
  const [lang, setLang] = useState(() => (localStorage.getItem("i18nextLng") ? i18n.language : "system"));

  // --- 故事 A：生成期间的通知（Android 专用行，其余平台不渲染） ---
  const [notifRowVisible] = useState(() => androidGenerationBridge() != null);
  const [notifGranted, setNotifGranted] = useState(() => isNotificationPermissionGranted());
  useEffect(() => {
    if (!notifRowVisible) return;
    const refresh = () => setNotifGranted(isNotificationPermissionGranted());
    refresh();
    // 从系统设置页返回时刷新授权状态（WebView 重新可见即触发）
    document.addEventListener("visibilitychange", refresh);
    return () => document.removeEventListener("visibilitychange", refresh);
  }, [notifRowVisible]);

  useEffect(() => {
    getVersion().then(setAppVersion).catch(() => setAppVersion(""));
  }, []);

  const pickLanguage = (code: string) => {
    if (code === "system") {
      localStorage.removeItem("i18nextLng");
      void i18n.changeLanguage(); // re-detect from the system
    } else {
      void i18n.changeLanguage(code);
    }
    setLang(code);
  };

  // ------------------------------------------------------------------
  // 故事 E 范围变更（PO 口径 2026-12-29）：「AI 服务」卡片与子页整块移除，
  // 不做条件分支。自定义模型三件套（KEY/BASE_URL/MODEL）唯一入口是预置
  // config.json（应用数据目录 → engine_model_configs.builtin，bootstrap 于
  // React 播种前读取，启动同步链自动生效）；调试包网关守卫的拒绝文案也指向
  // 这条通道。配置在下次冷启动时生效。
  // ------------------------------------------------------------------
  return (
    <div className="page" style={{ flex: 1, overflowY: "auto" }}>
      <div className="page-head">
        <button className="page-back" onClick={onClose} aria-label={t("common.back")}>
          ←
        </button>
        {t("settings.title")}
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
        <button className="srow" onClick={onOpenTasks}>
          <span className="si">⏰</span>
          <span className="slabel">{t("settings.tasksRow")}</span>
          <span className="chevron">▸</span>
        </button>
      </div>

      <div className="seclabel">{t("settings.groupGeneral")}</div>
      <div className="row-group">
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
        {notifRowVisible && (
          <button
            className="srow"
            style={{ alignItems: "center" }}
            onClick={openNotificationSettings}
          >
            <span className="si">🔔</span>
            <span
              className="slabel"
              style={{ display: "flex", flexDirection: "column", alignItems: "flex-start", gap: 2 }}
            >
              {t("settings.notifRowTitle")}
              <span style={{ fontSize: 12, color: notifGranted ? "var(--text-3)" : "var(--warning)", fontWeight: 400, textAlign: "left" }}>
                {notifGranted ? t("settings.notifRowSub") : t("settings.notifRowSubOff")}
              </span>
            </span>
            <span className="chevron">▸</span>
          </button>
        )}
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
