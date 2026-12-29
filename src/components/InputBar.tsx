import { useState, useRef, useEffect, useCallback, useSyncExternalStore } from "react";
import { invoke } from "@tauri-apps/api/core";
import { convertFileSrc } from "@tauri-apps/api/core";
import { useTranslation } from "react-i18next";
import type { AgentEngineId, EngineModelConfigs, ModelEntry } from "../types";
import { ENGINE_MODEL_ENV_KEY } from "../types";
import { getExtension, IMAGE_EXTENSIONS } from "../preview";
import { subscribeGateway, gatewayStatus } from "../lib/gateway";
import { isImeEnter, noteCompositionEnd } from "../lib/imeEnterGuard";
import { dedupeModels, showModelPicker } from "../lib/modelCatalog";
import { listen } from "@tauri-apps/api/event";

interface InputBarProps {
  onSend: (msg: string, images?: string[]) => void;
  onStop: () => void;
  isGenerating: boolean;
  value: string;
  onChange: (v: string) => void;
  textareaRef: React.RefObject<HTMLTextAreaElement | null>;
  engine?: AgentEngineId;
  model?: string;
  onModelChange: (model: string | undefined) => void;
  engineModelConfigs: EngineModelConfigs;
}

const MAX_CHARS = 8000;

function basename(p: string): string {
  const norm = p.replace(/\\/g, "/");
  const parts = norm.split("/").filter(Boolean);
  return parts[parts.length - 1] ?? p;
}

function mimeToExt(mime: string): string {
  const map: Record<string, string> = {
    "image/png": "png",
    "image/jpeg": "jpg",
    "image/gif": "gif",
    "image/webp": "webp",
    "image/svg+xml": "svg",
  };
  return map[mime] ?? "png";
}

const isImagePath = (path: string) => IMAGE_EXTENSIONS.has(getExtension(basename(path)));

/** Read a Blob as a bare base64 string so the backend can decode it to bytes. */
function blobToBase64(blob: Blob): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const result = reader.result;
      if (typeof result !== "string") {
        reject(new Error("Failed to read image"));
        return;
      }
      const comma = result.indexOf(",");
      resolve(comma >= 0 ? result.slice(comma + 1) : result);
    };
    reader.onerror = () => reject(reader.error ?? new Error("FileReader error"));
    reader.readAsDataURL(blob);
  });
}

export default function InputBar({
  onSend,
  onStop,
  isGenerating,
  value,
  onChange,
  textareaRef,
  engine,
  model,
  onModelChange,
  engineModelConfigs,
}: InputBarProps) {
  const { t } = useTranslation();
  const [modelDropdownOpen, setModelDropdownOpen] = useState(false);
  const [customModelInput, setCustomModelInput] = useState("");
  const [availableModels, setAvailableModels] = useState<ModelEntry[]>([]);
  /** Absolute file paths staged as attachments. Images ship as image content
   *  blocks; other files become @mentions the agent can read. */
  const [attachments, setAttachments] = useState<string[]>([]);
  const modelWrapperRef = useRef<HTMLDivElement>(null);
  const modelDropdownListRef = useRef<HTMLDivElement>(null);

  const configuredDefaultModelId = useCallback((): string | undefined => {
    if (!engine) return undefined;
    const cfg = engineModelConfigs[engine] as Record<string, string | undefined>;
    const v = cfg?.[ENGINE_MODEL_ENV_KEY[engine]];
    const trimmed = typeof v === "string" ? v.trim() : "";
    return trimmed || undefined;
  }, [engine, engineModelConfigs]);

  // Auto-resize textarea
  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    const lineHeight = 24;
    const min = lineHeight;
    const max = lineHeight * 8;
    el.style.height = `${Math.max(min, Math.min(el.scrollHeight, max))}px`;
  }, [value, textareaRef]);

  const acceptInputRef = useRef(false);
  useEffect(() => {
    acceptInputRef.current = !isGenerating;
  }, [isGenerating]);

  const addAttachments = useCallback((paths: string[]) => {
    if (paths.length === 0) return;
    setAttachments((prev) => {
      const seen = new Set(prev);
      const next = [...prev];
      for (const p of paths) {
        if (p && !seen.has(p)) {
          seen.add(p);
          next.push(p);
        }
      }
      return next;
    });
  }, []);

  const removeAttachment = useCallback((path: string) => {
    setAttachments((prev) => prev.filter((p) => p !== path));
  }, []);

  const handleSend = useCallback(() => {
    const trimmed = value.trim();
    if (isGenerating) return;
    if (!trimmed && attachments.length === 0) return;
    const imagePaths = attachments.filter(isImagePath);
    const mentions = attachments
      .filter((p) => !isImagePath(p))
      .map((p) => "@" + p)
      .join("\n");
    const finalMessage = trimmed
      ? mentions
        ? `${trimmed}\n\n${mentions}`
        : trimmed
      : mentions;
    onSend(finalMessage, imagePaths.length > 0 ? imagePaths : undefined);
    onChange("");
    setAttachments([]);
  }, [value, attachments, isGenerating, onSend, onChange]);

  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
      if (e.key === "Enter" && !e.shiftKey) {
        // CJK IME composition: Enter confirms the candidate, never submits.
        if (e.nativeEvent.isComposing || e.keyCode === 229) return;
        // Gboard 中文、三星键盘等输入法的流程里 compositionend 先于确认回车的 keydown
        // 到达（此时 isComposing 已是 false、keyCode 已是 13），上面两个信号都兜不住；
        // 「刚结束窗口」内的回车仍是确认上屏，不算发送，且不留默认副作用（textarea 会插换行）。
        if (isImeEnter(e.currentTarget, e.nativeEvent, performance.now())) {
          e.preventDefault();
          return;
        }
        e.preventDefault();
        handleSend();
      }
    },
    [handleSend]
  );

  // Files are picked through a hidden <input type=file> so the WebView hands us
  // real bytes, which we persist via save_uploaded_file into <data_dir>/uploads/
  // — a real path the agent can read on every platform.
  const fileInputRef = useRef<HTMLInputElement | null>(null);

  const uploadFiles = useCallback(
    async (files: FileList | File[]) => {
      const arr = Array.from(files);
      const paths: string[] = [];
      for (const file of arr) {
        try {
          const base64 = await blobToBase64(file);
          const path = await invoke<string>("save_uploaded_file", {
            data: base64,
            filename: file.name || "upload.bin",
          });
          paths.push(path);
        } catch (e) {
          console.error("[upload] failed for", file.name, e);
        }
      }
      if (paths.length > 0) addAttachments(paths);
    },
    [addAttachments],
  );

  const handlePickFiles = useCallback(() => {
    if (isGenerating) return;
    if (!fileInputRef.current) {
      const input = document.createElement("input");
      input.type = "file";
      input.multiple = true;
      input.style.display = "none";
      input.addEventListener("change", () => {
        const files = input.files;
        if (files && files.length > 0) {
          uploadFiles(files).catch((e) => console.error("[upload] failed:", e));
          input.value = "";
        }
      });
      document.body.appendChild(input);
      fileInputRef.current = input;
    }
    fileInputRef.current.click();
  }, [isGenerating, uploadFiles]);

  // Paste a screenshot / copied image.
  const handlePaste = useCallback(
    async (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
      if (!acceptInputRef.current) return;
      const items = e.clipboardData?.items;
      if (!items) return;
      let sawImage = false;
      for (const item of Array.from(items)) {
        if (item.kind === "file" && item.type.startsWith("image/")) {
          const file = item.getAsFile();
          if (!file) continue;
          sawImage = true;
          try {
            const base64 = await blobToBase64(file);
            const path = await invoke<string>("save_pasted_image", {
              data: base64,
              ext: mimeToExt(item.type),
            });
            addAttachments([path]);
          } catch {
            /* ignore decode/write failures */
          }
        }
      }
      if (sawImage) e.preventDefault();
    },
    [addAttachments]
  );

  // Close the model dropdown when clicking outside of it.
  useEffect(() => {
    if (!modelDropdownOpen) return;
    const onDown = (e: PointerEvent) => {
      const target = e.target as Node;
      if (modelWrapperRef.current && !modelWrapperRef.current.contains(target)) {
        setModelDropdownOpen(false);
        setCustomModelInput("");
      }
    };
    const id = requestAnimationFrame(() => {
      document.addEventListener("pointerdown", onDown);
    });
    return () => {
      cancelAnimationFrame(id);
      document.removeEventListener("pointerdown", onDown);
    };
  }, [modelDropdownOpen]);

  useEffect(() => {
    if (!modelDropdownOpen) return;
    requestAnimationFrame(() => {
      modelDropdownListRef.current?.scrollTo({ top: 0 });
    });
  }, [modelDropdownOpen]);

  const fetchModelsForEngine = useCallback((engineId: AgentEngineId, refresh = false) => {
    invoke<ModelEntry[]>("list_models", { engine: engineId, refresh })
      .then((models) => {
        const deduped = dedupeModels(models);
        setAvailableModels(deduped);
        // With the catalog gone (≤1), the model entry is gone with it — its
        // dropdown must not linger open or pop back on a later recovery.
        if (!showModelPicker(deduped)) {
          setModelDropdownOpen(false);
          setCustomModelInput("");
        }
      })
      .catch(() => {
        setAvailableModels([]);
        setModelDropdownOpen(false);
        setCustomModelInput("");
      });
  }, []);

  // Re-read when the model origin changes (e.g. the startup key claim arrives).
  const gateway = useSyncExternalStore(subscribeGateway, gatewayStatus, gatewayStatus);
  const modelOrigin = gateway ? `${gateway.activeSource}:${gateway.model ?? ""}` : "";
  useEffect(() => {
    if (!engine) return;
    fetchModelsForEngine(engine);
  }, [engine, fetchModelsForEngine, modelOrigin]);

  useEffect(() => {
    if (modelDropdownOpen && engine) {
      fetchModelsForEngine(engine);
    }
  }, [modelDropdownOpen, engine, fetchModelsForEngine]);

  // A saved model configuration (Settings → AI service, any of the three
  // fields) makes the backend refresh its catalog and report it; ask again at
  // once, without restarting anything. Debounced: the fields sync per
  // keystroke, and only the settled configuration is worth a request.
  useEffect(() => {
    if (!engine) return;
    let alive = true;
    let unlisten: (() => void) | undefined;
    let timer: ReturnType<typeof setTimeout> | undefined;
    listen("pixie-model-config-changed", () => {
      if (timer) clearTimeout(timer);
      timer = setTimeout(() => fetchModelsForEngine(engine, true), 600);
    })
      .then((fn) => {
        if (alive) unlisten = fn;
        else fn();
      })
      .catch(() => {});
    return () => {
      alive = false;
      unlisten?.();
      if (timer) clearTimeout(timer);
    };
  }, [engine, fetchModelsForEngine]);

  // Back from the background: the upstream may have changed while nobody was
  // looking. One lazy re-check per foreground — `refresh` skips the backend's
  // cache; no polling, nothing happens while backgrounded.
  useEffect(() => {
    if (!engine) return;
    const onVisibility = () => {
      if (document.visibilityState === "visible") fetchModelsForEngine(engine, true);
    };
    document.addEventListener("visibilitychange", onVisibility);
    return () => document.removeEventListener("visibilitychange", onVisibility);
  }, [engine, fetchModelsForEngine]);

  const handleSelectModel = useCallback((modelId: string | undefined) => {
    onModelChange(modelId);
    setModelDropdownOpen(false);
    setCustomModelInput("");
  }, [onModelChange]);

  const charCount = value.length;
  const nearLimit = charCount > MAX_CHARS * 0.9;
  const canSend = (value.trim().length > 0 || attachments.length > 0) && !isGenerating;

  const defaultModelLabel = (() => {
    if (!engine) return t("composer.autoModel");
    const configured = configuredDefaultModelId();
    const fallback = availableModels[0]?.id;
    const id = configured ?? fallback;
    if (!id) return t("composer.autoModel");
    return availableModels.find((m) => m.id === id)?.label ?? id;
  })();

  return (
    <div className="dock shrink-0">
      <div style={{ maxWidth: 760, margin: "0 auto", width: "100%" }}>
        {attachments.length > 0 && (
          <div style={{ display: "flex", flexWrap: "wrap", gap: 6, padding: "4px 2px" }}>
            {attachments.map((path) => {
              const isImg = isImagePath(path);
              return (
                <span
                  key={path}
                  className="dchip on"
                  style={{ paddingRight: 4 }}
                >
                  {isImg ? (
                    <img
                      src={convertFileSrc(path)}
                      alt={basename(path)}
                      style={{ width: 18, height: 18, borderRadius: 5, objectFit: "cover" }}
                    />
                  ) : (
                    <span>📎</span>
                  )}
                  <span className="line-clamp-1" style={{ maxWidth: 140 }}>
                    {basename(path)}
                  </span>
                  <button
                    type="button"
                    onClick={() => removeAttachment(path)}
                    style={{
                      background: "none",
                      border: "none",
                      color: "inherit",
                      cursor: "pointer",
                      padding: "0 2px",
                      fontSize: 12,
                    }}
                    aria-label={t("common.delete")}
                  >
                    ✕
                  </button>
                </span>
              );
            })}
          </div>
        )}

        {/* Chips row: attach · model */}
        <div className="dockchips">
          <button
            type="button"
            className="dchip"
            onClick={handlePickFiles}
            disabled={isGenerating}
            title={t("common.open")}
          >
            <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
              <path d="M12 5v14M5 12h14" />
            </svg>
          </button>
          {/* Story E: with 0 or 1 selectable model there is nothing to pick —
              the whole model entry (chip, dropdown, custom input) stays out of
              the DOM, leaving the chips row with just the attach button. */}
          {engine && showModelPicker(availableModels) && (
            <div ref={modelWrapperRef} style={{ position: "relative", flexShrink: 0 }}>
              <button
                type="button"
                className={`dchip${model ? " on" : ""}`}
                onClick={() => {
                  if (isGenerating) return;
                  setModelDropdownOpen((v) => {
                    const next = !v;
                    if (next) setCustomModelInput("");
                    return next;
                  });
                }}
                disabled={isGenerating}
              >
                <span className="dchip-label">
                  {model
                    ? (availableModels.find((m) => m.id === model)?.label ?? model)
                    : defaultModelLabel}
                </span>
                <span style={{ fontSize: 9, opacity: 0.7 }}>▾</span>
              </button>
              {modelDropdownOpen && (
                <div
                  ref={modelDropdownListRef}
                  className="card"
                  style={{
                    position: "absolute",
                    bottom: "calc(100% + 6px)",
                    left: 0,
                    width: 220,
                    maxHeight: 240,
                    overflowY: "auto",
                    zIndex: 50,
                    padding: 4,
                    boxShadow: "var(--shadow-2)",
                  }}
                >
                  <button
                    type="button"
                    onClick={() => handleSelectModel(undefined)}
                    className="hmenu-item"
                    style={{
                      display: "block",
                      width: "100%",
                      textAlign: "left",
                      padding: "8px 10px",
                      fontSize: 12.5,
                      background: "none",
                      border: "none",
                      borderRadius: 8,
                      cursor: "pointer",
                      color: !model ? "var(--accent)" : "var(--text)",
                      fontWeight: !model ? 600 : 400,
                    }}
                  >
                    {t("composer.autoModel")}
                  </button>
                  {availableModels.map((m) => (
                    <button
                      key={m.id}
                      type="button"
                      onClick={() => handleSelectModel(m.id)}
                      style={{
                        display: "block",
                        width: "100%",
                        textAlign: "left",
                        padding: "8px 10px",
                        fontSize: 12.5,
                        background: "none",
                        border: "none",
                        borderRadius: 8,
                        cursor: "pointer",
                        color: model === m.id ? "var(--accent)" : "var(--text)",
                        fontWeight: model === m.id ? 600 : 400,
                      }}
                      title={m.id}
                    >
                      <span className="dchip-menu-label">{m.label}</span>
                    </button>
                  ))}
                  <div style={{ borderTop: "1px solid var(--border)", marginTop: 4, paddingTop: 6, padding: "6px 8px" }}>
                    <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                      <input
                        type="text"
                        value={customModelInput}
                        onChange={(e) => setCustomModelInput(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === "Enter") {
                            if (isImeEnter(e.currentTarget, e.nativeEvent, performance.now())) {
                              e.preventDefault();
                              return;
                            }
                            if (customModelInput.trim()) {
                              e.preventDefault();
                              handleSelectModel(customModelInput.trim());
                            }
                          }
                        }}
                        onCompositionEnd={(e) => noteCompositionEnd(e.currentTarget, performance.now())}
                        placeholder={t("ai.fieldModel")}
                        style={{
                          flex: 1,
                          fontSize: 12,
                          background: "var(--surface-2)",
                          border: "1px solid var(--border)",
                          borderRadius: 8,
                          padding: "5px 8px",
                          outline: "none",
                          color: "var(--text)",
                          minWidth: 0,
                        }}
                      />
                      {customModelInput.trim() && (
                        <button
                          type="button"
                          onClick={() => handleSelectModel(customModelInput.trim())}
                          style={{
                            fontSize: 11,
                            color: "var(--accent)",
                            background: "none",
                            border: "none",
                            cursor: "pointer",
                            flexShrink: 0,
                          }}
                        >
                          {t("common.confirm")}
                        </button>
                      )}
                    </div>
                  </div>
                </div>
              )}
            </div>
          )}
        </div>

        {/* Composer pill */}
        <div className="composer">
          <textarea
            ref={textareaRef}
            value={value}
            onChange={(e) => onChange(e.target.value)}
            onKeyDown={handleKeyDown}
            onCompositionEnd={(e) => noteCompositionEnd(e.currentTarget, performance.now())}
            onPaste={handlePaste}
            placeholder={t("composer.placeholder")}
            rows={1}
            maxLength={MAX_CHARS}
          />
          {isGenerating ? (
            <button
              onClick={onStop}
              className="cbtn cbtn-stop"
              title={t("composer.stop")}
              aria-label={t("composer.stop")}
            >
              <svg width="14" height="14" viewBox="0 0 16 16" fill="currentColor">
                <rect x="3" y="3" width="10" height="10" rx="1" />
              </svg>
            </button>
          ) : (
            <button
              onClick={handleSend}
              disabled={!canSend}
              className="cbtn cbtn-send"
              title={t("common.confirm")}
              aria-label={t("common.confirm")}
            >
              <svg width="15" height="15" viewBox="0 0 16 16" fill="currentColor">
                <path d="M8 2L14 9H10V14H6V9H2L8 2Z" />
              </svg>
            </button>
          )}
        </div>

        {charCount > MAX_CHARS * 0.9 && (
          <div className="dock-note">
            <span style={nearLimit ? { color: "var(--danger)" } : undefined}>
              {charCount.toLocaleString()} / {MAX_CHARS.toLocaleString()}
            </span>
          </div>
        )}
      </div>
    </div>
  );
}
