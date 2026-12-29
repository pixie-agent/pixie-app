import { useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import type { Conversation } from "../types";
import { isImeEnter, noteCompositionEnd } from "../lib/imeEnterGuard";

/** Props for HistorySheet */
interface HistorySheetProps {
  onClose: () => void;
  conversations: Conversation[];
  activeId: string | null;
  generatingIds: Set<string>;
  onSelect: (id: string) => void;
  onNewChat: () => void;
  onRename: (id: string, title: string) => void;
  onDelete: (id: string) => void;
}

type DayGroup = "today" | "yesterday" | "within7" | "earlier";

function dayGroupOf(ts: number): DayGroup {
  const now = new Date();
  const d = new Date(ts);
  const startOfDay = (x: Date) =>
    new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
  const diffDays = Math.floor((startOfDay(now) - startOfDay(d)) / 86400000);
  if (diffDays <= 0) return "today";
  if (diffDays === 1) return "yesterday";
  if (diffDays < 7) return "within7";
  return "earlier";
}

function shortTime(ts: number, group: DayGroup): string {
  const d = new Date(ts);
  if (group === "today") {
    return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
  }
  if (group === "yesterday") return "";
  return `${String(d.getMonth() + 1).padStart(2, "0")}/${String(d.getDate()).padStart(2, "0")}`;
}

/** Bottom sheet listing conversations, grouped by day, with search. */
export default function HistorySheet({
  onClose,
  conversations,
  activeId,
  generatingIds,
  onSelect,
  onNewChat,
  onRename,
  onDelete,
}: HistorySheetProps) {
  const { t } = useTranslation();
  const [query, setQuery] = useState("");
  const [menuId, setMenuId] = useState<string | null>(null);
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameValue, setRenameValue] = useState("");
  const renameInputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (renamingId) renameInputRef.current?.focus();
  }, [renamingId]);

  const groups = useMemo(() => {
    const q = query.trim().toLowerCase();
    const filtered = conversations.filter((c) => {
      if (!q) return true;
      return c.title.toLowerCase().includes(q);
    });
    const sorted = [...filtered].sort((a, b) => b.updatedAt - a.updatedAt);
    const out: { key: DayGroup; items: Conversation[] }[] = [];
    for (const c of sorted) {
      const g = dayGroupOf(c.updatedAt);
      const last = out[out.length - 1];
      if (last && last.key === g) last.items.push(c);
      else out.push({ key: g, items: [c] });
    }
    return out;
  }, [conversations, query]);

  const groupLabel = (g: DayGroup) => t(`history.${g}`);

  const commitRename = () => {
    if (renamingId) {
      const v = renameValue.trim();
      if (v) onRename(renamingId, v);
    }
    setRenamingId(null);
  };

  return (
    <>
      <div className="backdrop" onClick={onClose} />
      <div className="sheet" role="dialog" aria-label={t("history.title")}>
        <div className="sheet-grip" />
        <div className="sheet-head">
          <span className="sheet-title">{t("history.title")}</span>
          <button
            className="sheet-close"
            onClick={onClose}
            aria-label={t("common.close")}
          >
            ✕
          </button>
        </div>
        <div className="hsearch">
          <span className="si">🔍</span>
          <input
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder={t("history.search")}
          />
        </div>
        <div className="sheet-body">
          {groups.length === 0 && (
            <div className="preview-empty">{t("history.empty")}</div>
          )}
          {groups.map((g) => (
            <div key={g.key}>
              <div className="hgroup">{groupLabel(g.key)}</div>
              {g.items.map((c) => {
                const generating = generatingIds.has(c.id);
                const time = shortTime(c.updatedAt, g.key);
                const active = c.id === activeId;
                return (
                  <div
                    key={c.id}
                    style={{ position: "relative" }}
                  >
                    <div
                      className={`hrow${active ? " active" : ""}`}
                      onClick={() => {
                        if (renamingId !== c.id) {
                          onSelect(c.id);
                          onClose();
                        }
                      }}
                      role="button"
                      tabIndex={0}
                      onKeyDown={(e) => {
                        if (e.key === "Enter" && renamingId !== c.id) {
                          onSelect(c.id);
                          onClose();
                        }
                      }}
                    >
                      <div className="hmain">
                        {renamingId === c.id ? (
                          <input
                            ref={renameInputRef}
                            value={renameValue}
                            onChange={(e) => setRenameValue(e.target.value)}
                            onClick={(e) => e.stopPropagation()}
                            onKeyDown={(e) => {
                              e.stopPropagation();
                              if (e.key === "Enter") {
                                // IME 组字回车不算确认改名（含 compositionend 后紧随的确认回车，见 imeEnterGuard）。
                                if (isImeEnter(e.currentTarget, e.nativeEvent, performance.now())) {
                                  e.preventDefault();
                                  return;
                                }
                                commitRename();
                              }
                              if (e.key === "Escape") setRenamingId(null);
                            }}
                            onCompositionEnd={(e) => noteCompositionEnd(e.currentTarget, performance.now())}
                            onBlur={commitRename}
                            style={{
                              background: "var(--surface-2)",
                              border: "1px solid var(--accent)",
                              borderRadius: 8,
                              padding: "4px 8px",
                              fontSize: 14,
                              outline: "none",
                              width: "100%",
                              boxSizing: "border-box",
                            }}
                          />
                        ) : (
                          <div className="htitle">
                            {generating && <span className="gen-dot" />}
                            <span className="line-clamp-1">
                              {c.title || t("history.untitled")}
                            </span>
                          </div>
                        )}
                      </div>
                      {!renamingId && (
                        <>
                          {time && <span className="hspan">{time}</span>}
                          {g.key === "yesterday" && !time && (
                            <span className="hspan">{t("history.yesterday")}</span>
                          )}
                          <button
                            className="hmenu-btn"
                            onClick={(e) => {
                              e.stopPropagation();
                              setMenuId(menuId === c.id ? null : c.id);
                            }}
                            aria-label={t("common.edit")}
                          >
                            ⋯
                          </button>
                        </>
                      )}
                    </div>
                    {menuId === c.id && (
                      <div
                        className="hmenu"
                        style={{ top: 8 }}
                        onClick={() => setMenuId(null)}
                      >
                        <button
                          onClick={() => {
                            setRenamingId(c.id);
                            setRenameValue(c.title || "");
                            setMenuId(null);
                          }}
                        >
                          ✏️ {t("history.rename")}
                        </button>
                        <button
                          className="danger"
                          onClick={() => {
                            onDelete(c.id);
                            setMenuId(null);
                          }}
                        >
                          🗑 {t("history.delete")}
                        </button>
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          ))}
        </div>
        <div style={{ padding: "6px 20px 14px", flexShrink: 0 }}>
          <button
            className="btn btn-primary"
            style={{ width: "100%" }}
            onClick={() => {
              onNewChat();
              onClose();
            }}
          >
            ＋ {t("nav.newChat")}
          </button>
        </div>
      </div>
    </>
  );
}
