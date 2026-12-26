import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { useTranslation } from "react-i18next";
import type { FileEntry, WorkspaceState } from "../types";
import { basename, isPreviewableFile } from "../preview";

interface WorkspaceSheetProps {
  onClose: () => void;
  workspaces: WorkspaceState[];
  activeWorkspaceId: string | null;
  onSelect: (id: string) => void;
  onPickFolder: () => void;
  onOpenFile: (path: string) => void;
}

const RECENT_LIMIT = 8;

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function formatAge(ms: number): string {
  if (!ms) return "";
  const diff = Date.now() - ms;
  const min = Math.floor(diff / 60_000);
  if (min < 1) return "<1m";
  if (min < 60) return `${min}m`;
  const h = Math.floor(min / 60);
  if (h < 24) return `${h}h`;
  const d = Math.floor(h / 24);
  if (d < 7) return `${d}d`;
  return `${Math.floor(d / 7)}w`;
}

/** Bottom sheet: current workspace card, its recent files, folder picker. */
export default function WorkspaceSheet({
  onClose,
  workspaces,
  activeWorkspaceId,
  onSelect,
  onPickFolder,
  onOpenFile,
}: WorkspaceSheetProps) {
  const { t } = useTranslation();
  const [recent, setRecent] = useState<FileEntry[] | null>(null);

  const active =
    workspaces.find((w) => w.id === activeWorkspaceId) ??
    workspaces[0] ??
    null;
  const activePath = active?.path ?? null;

  useEffect(() => {
    if (!activePath) return;
    let cancelled = false;
    invoke<FileEntry[]>("list_directory", { path: activePath })
      .then((entries) => {
        if (cancelled) return;
        const files = entries
          .filter((e) => !e.is_dir)
          .sort((a, b) => (b.modified ?? 0) - (a.modified ?? 0))
          .slice(0, RECENT_LIMIT);
        setRecent(files);
      })
      .catch(() => {
        if (!cancelled) setRecent([]);
      });
    return () => {
      cancelled = true;
    };
  }, [activePath]);

  return (
    <>
      <div className="backdrop" onClick={onClose} />
      <div className="sheet" role="dialog" aria-label={t("workspace.title")}>
        <div className="sheet-grip" />
        <div className="sheet-head">
          <span className="sheet-title">{t("workspace.title")}</span>
          <button
            className="sheet-close"
            onClick={onClose}
            aria-label={t("common.close")}
          >
            ✕
          </button>
        </div>
        <div className="sheet-body">
          {active && (
            <div
              className="ws-card selected"
              onClick={() => {
                onSelect(active.id);
                onClose();
              }}
            >
              <div className="wi">📁</div>
              <div style={{ flex: 1, minWidth: 0 }}>
                <div className="ws-name">{active.name}</div>
                <div className="ws-path">{active.path}</div>
              </div>
              <span className="ws-badge">{t("workspace.current")}</span>
            </div>
          )}

          <div className="ws-seclabel">{t("workspace.recent")}</div>
          {recent === null ? (
            <div className="preview-empty">{t("common.loading")}</div>
          ) : recent.length === 0 ? (
            <div className="preview-empty">{t("workspace.empty")}</div>
          ) : (
            recent.map((f) => (
              <button
                key={f.path}
                className="ws-file"
                onClick={() => {
                  if (isPreviewableFile(f.name)) {
                    onOpenFile(f.path);
                    onClose();
                  }
                }}
              >
                <span className="fi">{isPreviewableFile(f.name) ? "📄" : "📦"}</span>
                <span className="wf-name">{basename(f.path)}</span>
                <span className="wf-time">
                  {formatAge(f.modified)}
                  {` · ${formatSize(f.size)}`}
                </span>
              </button>
            ))
          )}

          <button className="ws-add" onClick={() => { onPickFolder(); onClose(); }}>
            ＋ {t("workspace.add")}
          </button>
          <div className="ws-privacy">{t("workspace.privacy")}</div>
        </div>
      </div>
    </>
  );
}
