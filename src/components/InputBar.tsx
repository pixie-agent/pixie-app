import { useState, useRef, useEffect, useCallback, useSyncExternalStore } from "react";
import { invoke } from "@tauri-apps/api/core";
import { convertFileSrc } from "@tauri-apps/api/core";
import { useTranslation } from "react-i18next";
import type { AgentEngineId, EngineModelConfigs, ModelEntry } from "../types";
import { ENGINE_MODEL_ENV_KEY } from "../types";
import { getExtension, IMAGE_EXTENSIONS } from "../preview";
import { subscribeGateway, gatewayStatus } from "../lib/gateway";

interface InputBarProps {
  onSend: (msg: string, images?: string[]) => void;
  onStop: () => void;
  isGenerating: boolean;
  /** Whether a workspace folder is active. Without one, tapping the input
   *  opens the workspace sheet instead of typing (spec §4.5). */
  hasWorkspace: boolean;
  onOpenWorkspace: () => void;
  value: string;
  onChange: (v: string) => void;
  textareaRef: React.RefObject<HTMLTextAreaElement | null>;
  workspacePath: string | null;
  engine?: AgentEngineId;
  model?: string;
  onModelChange: (model: string | undefined) => void;
  engineModelConfigs: EngineModelConfigs;
  kbEnabled: boolean;
  onToggleKb: () => void;
}

const MAX_CHARS = 8000;

function basename(p: string): string {
  const norm = p.replace(/\\/g, "/");
  const parts = norm.split("/").filter(Boolean);
  return parts[parts.length - 1] ?? p;
}

function toWorkspaceRelative(absPath: string, workspace?: string | null): string {
  if (workspace && absPath.startsWith(workspace)) {
    const rel = absPath.slice(workspace.length).replace(/^[/\\]/, "");
    if (rel) return rel;
  }
  return absPath;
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
  hasWorkspace,
  onOpenWorkspace,
  value,
  onChange,
  textareaRef,
  workspacePath,
  engine,
  model,
  onModelChange,
  engineModelConfigs,
  kbEnabled,
  onToggleKb,
}: InputBarProps) {
  const { t } = useTranslation();
  const [modelDropdownOpen, setModelDropdownOpen] = useState(false);
  const [customModelInput, setCustomModelInput] = useState("");
  const [availableModels, setAvailableModels] = useState<ModelEntry[]>([]);
  /** Absolute file paths staged as attachments. Images ship as image content
   *  blocks; other files become @mentions relative to the workspace. */
  const [attachments, setAttachments] = useState<string[]>([]);
  const modelWrapperRef = useRef<HTMLDivElement>(null);
  const modelDropdownListRef = useRef<HTMLDivElement>(null);

  const disabled = !hasWorkspace;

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
    acceptInputRef.current = !disabled && !isGenerating;
  }, [disabled, isGenerating]);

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
    if (isGenerating || disabled) return;
    if (!trimmed && attachments.length === 0) return;
    const imagePaths = attachments.filter(isImagePath);
    const mentions = attachments
      .filter((p) => !isImagePath(p))
      .map((p) => "@" + toWorkspaceRelative(p, workspacePath))
      .join("\n");
    const finalMessage = trimmed
      ? mentions
        ? `${trimmed}\n\n${mentions}`
        : trimmed
      : mentions;
    onSend(finalMessage, imagePaths.length > 0 ? imagePaths : undefined);
    onChange("");
    setAttachments([]);
  }, [value, attachments, isGenerating, disabled, onSend, onChange, workspacePath]);

  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
      if (e.key === "Enter" && !e.shiftKey) {
        // CJK IME composition: Enter confirms the candidate, never submits.
        if (e.nativeEvent.isComposing || e.keyCode === 229) return;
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
    if (disabled || isGenerating) return;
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
  }, [disabled, isGenerating, uploadFiles]);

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

  const fetchModelsForEngine = useCallback((engineId: AgentEngineId) => {
    invoke<ModelEntry[]>("list_models", { engine: engineId })
      .then((models) => {
        const seen = new Set<string>();
        const deduped: ModelEntry[] = [];
        for (const m of models) {
          const id = (m.id ?? "").trim();
          if (!id || seen.has(id)) continue;
          seen.add(id);
          deduped.push({ ...m, id });
        }
        setAvailableModels(deduped);
      })
      .catch(() => {
        setAvailableModels([]);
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

  const handleSelectModel = useCallback((modelId: string | undefined) => {
    onModelChange(modelId);
    setModelDropdownOpen(false);
    setCustomModelInput("");
  }, [onModelChange]);

  const charCount = value.length;
  const nearLimit = charCount > MAX_CHARS * 0.9;
  const canSend = (value.trim().length > 0 || attachments.length > 0) && !disabled;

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
              const rel = toWorkspaceRelative(path, workspacePath);
              const isImg = isImagePath(path);
              return (
                <span
                  key={path}
                  className="dchip on"
                  title={rel}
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

        {/* Chips row: attach · knowledge · model */}
        <div className="dockchips">
          <button
            type="button"
            className="dchip"
            onClick={handlePickFiles}
            disabled={disabled || isGenerating}
            title={t("common.open")}
          >
            <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
              <path d="M12 5v14M5 12h14" />
            </svg>
          </button>
          <button
            type="button"
            className={`dchip${kbEnabled ? " on" : ""}`}
            onClick={onToggleKb}
            title={t("composer.kb")}
          >
            🗂 {t("composer.kb")}
          </button>
          {engine && (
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
                {model
                  ? (availableModels.find((m) => m.id === model)?.label ?? model)
                  : defaultModelLabel}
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
                      {m.label}
                    </button>
                  ))}
                  <div style={{ borderTop: "1px solid var(--border)", marginTop: 4, paddingTop: 6, padding: "6px 8px" }}>
                    <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                      <input
                        type="text"
                        value={customModelInput}
                        onChange={(e) => setCustomModelInput(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === "Enter" && customModelInput.trim()) {
                            e.preventDefault();
                            handleSelectModel(customModelInput.trim());
                          }
                        }}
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
            onPaste={handlePaste}
            onClick={() => {
              if (disabled) onOpenWorkspace();
            }}
            onFocus={() => {
              if (disabled) onOpenWorkspace();
            }}
            readOnly={disabled}
            placeholder={
              disabled
                ? t("composer.placeholderNoWorkspace")
                : isGenerating
                  ? t("composer.placeholder")
                  : t("composer.placeholder")
            }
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
