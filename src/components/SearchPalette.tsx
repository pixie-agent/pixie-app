import { useState, useEffect, useRef, useCallback } from "react";
import { invoke } from "@tauri-apps/api/core";
import { useTranslation } from "react-i18next";
import type { KbSearchResult } from "../types";
import { getConfig } from "../lib/storage";
import { isImeEnter, noteCompositionEnd } from "../lib/imeEnterGuard";

const DEBOUNCE_MS = 350;

interface SearchPaletteProps {
  onClose: () => void;
  /** Open a file in the preview sheet. */
  onOpenPreview: (path: string) => void;
}

export default function SearchPalette({ onClose, onOpenPreview }: SearchPaletteProps) {
  return <SearchPaletteInner onClose={onClose} onOpenPreview={onOpenPreview} />;
}

function SearchPaletteInner({ onClose, onOpenPreview }: SearchPaletteProps) {
  const { t } = useTranslation();
  const [query, setQuery] = useState("");
  const [results, setResults] = useState<KbSearchResult[]>([]);
  const [loading, setLoading] = useState(false);
  const [selected, setSelected] = useState(0);
  const inputRef = useRef<HTMLInputElement>(null);
  const timerRef = useRef<ReturnType<typeof setTimeout>>(undefined);
  // Request serial number to discard stale responses.
  const seqRef = useRef(0);

  // Focus the input on mount.
  useEffect(() => {
    const timer = setTimeout(() => inputRef.current?.focus(), 0);
    return () => clearTimeout(timer);
  }, []);

  // Debounced search — fires 350 ms after the user stops typing.
  useEffect(() => {
    if (timerRef.current) clearTimeout(timerRef.current);

    if (query.trim().length < 2) {
      return;
    }

    const seq = ++seqRef.current;

    timerRef.current = setTimeout(async () => {
      try {
        const vaultPath = getConfig().vaultPath ?? null;
        const hits = await invoke<KbSearchResult[]>("search_kb", {
          query: query.trim(),
          vaultPath,
        });
        // Only update if this is still the latest request.
        if (seqRef.current === seq) {
          setResults(hits);
          setSelected(0);
        }
      } catch (e) {
        console.error("[search] failed:", e);
        if (seqRef.current === seq) setResults([]);
      } finally {
        if (seqRef.current === seq) setLoading(false);
      }
    }, DEBOUNCE_MS);

    return () => {
      if (timerRef.current) clearTimeout(timerRef.current);
    };
  }, [query]);

  // Keyboard navigation.
  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        onClose();
        return;
      }
      if (e.key === "ArrowDown") {
        e.preventDefault();
        setSelected((s) => Math.min(s + 1, results.length - 1));
        return;
      }
      if (e.key === "ArrowUp") {
        e.preventDefault();
        setSelected((s) => Math.max(s - 1, 0));
        return;
      }
      if (e.key === "Enter" && results.length > 0) {
        // IME 组字回车不算打开结果（含 compositionend 后紧随的确认回车，见 imeEnterGuard）。
        if (isImeEnter(e.currentTarget, e.nativeEvent, performance.now())) {
          e.preventDefault();
          return;
        }
        e.preventDefault();
        onOpenPreview(results[selected].path);
        return;
      }
    },
    [results, selected, onClose, onOpenPreview],
  );

  return (
    <div className="fixed inset-0 z-50" style={{ background: "rgba(0,0,0,.4)" }} onClick={onClose}>
      <div
        className="sheet-center"
        style={{ top: "12vh", maxHeight: "62vh" }}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="sheet-grip" />
        <div className="sheet-head">
          <span className="sheet-title">{t("search.title")}</span>
          <button className="sheet-close" onClick={onClose} aria-label={t("common.close")}>
            ✕
          </button>
        </div>

        {/* Search input */}
        <div className="hsearch">
          <span className="si">⌕</span>
          <input
            ref={inputRef}
            type="text"
            value={query}
            onChange={(e) => {
              const next = e.target.value;
              setQuery(next);
              setSelected(0);

              if (timerRef.current) clearTimeout(timerRef.current);

              if (next.trim().length < 2) {
                // Cancel any in-flight requests and clear the list immediately.
                seqRef.current++;
                setResults([]);
                setLoading(false);
              } else {
                setLoading(true);
              }
            }}
            onKeyDown={handleKeyDown}
            onCompositionEnd={(e) => noteCompositionEnd(e.currentTarget, performance.now())}
            placeholder={t("search.placeholder")}
            autoFocus
          />
          {loading && <span className="gen-dot" style={{ flexShrink: 0 }} />}
        </div>

        {/* Results */}
        {results.length > 0 && (
          <div style={{ flex: 1, overflowY: "auto", minHeight: 0 }}>
            {results.map((result, i) => (
              <button
                key={result.conversation_id || result.path}
                onClick={() => {
                  setSelected(i);
                  onOpenPreview(result.path);
                }}
                className={`hrow ${i === selected ? "active" : ""}`}
              >
                <div className="hmain">
                  <span className="htitle">{result.title}</span>
                  <span className="hsub">{result.snippet}</span>
                  {result.tags.length > 0 && (
                    <span style={{ display: "flex", gap: 4, marginTop: 4 }}>
                      {result.tags.slice(0, 2).map((tag) => (
                        <span key={tag} className="chip" style={{ fontSize: 10 }}>
                          {tag}
                        </span>
                      ))}
                    </span>
                  )}
                  {result.created && (
                    <span className="hsub" style={{ opacity: 0.6 }}>
                      {result.created.split("T")[0]}
                    </span>
                  )}
                </div>
              </button>
            ))}
          </div>
        )}

        {/* Empty state */}
        {query.trim().length >= 2 && !loading && results.length === 0 && (
          <div style={{ padding: "28px 20px", textAlign: "center" }}>
            <p style={{ fontSize: 14, color: "var(--text-2)" }}>{t("search.noResults")}</p>
          </div>
        )}
      </div>
    </div>
  );
}
