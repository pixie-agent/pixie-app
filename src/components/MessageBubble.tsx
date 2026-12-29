import {
  memo,
  useState,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  type ComponentPropsWithoutRef,
} from "react";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import rehypeRaw from "rehype-raw";
import { PrismLight as SyntaxHighlighter } from "react-syntax-highlighter";
import { oneDark, oneLight } from "react-syntax-highlighter/dist/esm/styles/prism";
// Registers the curated language set on the shared refractor singleton that
// PrismLight (and highlight.ts) both use. Side-effect-only by design.
import "../lib/refractor";
import { useTranslation } from "react-i18next";
import type { Message, PreviewRequest, ToolStep } from "../types";
import { basename, isPreviewableFile } from "../preview";
import { processHeadInterrupted } from "../lib/recovery";
import { convertFileSrc } from "@tauri-apps/api/core";
import { open as shellOpen } from "@tauri-apps/plugin-shell";

interface MessageBubbleProps {
  message: Message;
  /** The working directory — its prefix is hidden from displayed tool text. */
  basePath?: string | null;
  onOpenPreview: (t: PreviewRequest) => void;
  onRetry?: () => void;
  onDelete?: () => void;
  /** B3 重新回答 (design spec §2.1): regenerate the whole round from the
   *  original user message, discarding this reply — the old retry semantics,
   *  no confirmation dialog. ChatView provides it only on the most recent
   *  failed assistant bubble; the entry is degraded action-row styling and
   *  must not compete with the primary「继续」. */
  onRegenerate?: () => void;
  /** Interrupted messages only: show the「内容已保留…」hint line. ChatView
   *  passes true for the first interrupted message on screen (design spec §2:
   *  later ones show the title only, to reduce noise). */
  showHint?: boolean;
  /** B2 一键继续: resume this interrupted / failed-empty bubble in place.
   *  Provided only when the conversation is not already generating. */
  onContinue?: () => void;
  /** B2: present while THIS bubble is being resumed — content still equals
   *  the seed prefix (no first token yet), showing the「正在接着写…」strip;
   *  it disappears on the first streamed token. */
  resumePrefix?: string;
}

// ---------------------------------------------------------------------------
// Small shared pieces
// ---------------------------------------------------------------------------

function CopyButton({ text }: { text: string }) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);

  const handleCopy = useCallback(() => {
    navigator.clipboard.writeText(text).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    });
  }, [text]);

  return (
    <button onClick={handleCopy} className="copy-code-btn">
      {copied ? t("common.copied") : t("common.copy")}
    </button>
  );
}

function copyText(text: string): void {
  navigator.clipboard.writeText(text).catch(() => {});
}

/** Render user message content. Legacy messages may start with an injected
 *  context block wrapped in <details>…</details>; it is no longer shown — only
 *  the question the user actually typed. */
function UserContent({ content }: { content: string }) {
  const stripped = content.replace(/^<details\b[\s\S]*?<\/details>\s*/, "").trim();
  return (
    <p style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere", margin: 0 }}>
      {stripped}
    </p>
  );
}

// ---------------------------------------------------------------------------
// Process card (spec §4.4) — human-language progress instead of raw tool steps
// ---------------------------------------------------------------------------

/** i18n verb key for a tool name. */
function verbKeyForTool(name: string): string {
  const n = name.toLowerCase();
  if (n === "bash") return "vCommand";
  if (n === "read") return "vRead";
  if (n === "edit" || n === "multiedit" || n === "notebookedit") return "vEdit";
  if (n === "write") return "vWrite";
  if (n === "glob" || n === "grep" || n === "websearch" || n === "webfetch") return "vSearch";
  if (n.startsWith("task")) return "vTask";
  if (n === "list_directory") return "vList";
  return "vOther";
}

/** Emoji per tool family for the step icon. */
function iconForTool(name: string): string {
  const n = name.toLowerCase();
  if (n === "bash") return "⚡";
  if (n === "read") return "📖";
  if (n === "edit" || n === "multiedit" || n === "notebookedit") return "✏️";
  if (n === "write") return "📝";
  if (n === "glob" || n === "grep") return "🔍";
  if (n === "task" || n === "agent") return "🤖";
  if (n === "webfetch" || n === "websearch") return "🌐";
  if (n === "list_directory") return "📂";
  return "🛠️";
}

/** The file path a file-touching tool acted on, if any. */
function toolFilePath(step: ToolStep): string | null {
  const input = (step.input ?? null) as Record<string, unknown> | null;
  if (!input) return null;
  for (const k of ["file_path", "notebook_path", "path"]) {
    const v = input[k];
    if (typeof v === "string" && v.trim()) return v;
  }
  return null;
}

/** Hide where files live on disk: drop the working-directory prefix from
 *  technical text (tool inputs/results) before showing it. */
function stripBasePath(text: string, basePath?: string | null): string {
  if (!basePath) return text;
  return text.split(basePath + "/").join("").split(basePath).join("");
}

/** Unique file paths touched by this turn's tools. */
function filesTouched(tools: ToolStep[]): string[] {
  const out: string[] = [];
  for (const t of tools) {
    const p = toolFilePath(t);
    if (p && !out.includes(p)) out.push(p);
  }
  return out;
}

/** Truncate a long string to `max` chars (whitespace-collapsed). */
function truncateText(s: string, max: number): string {
  const single = s.replace(/\s+/g, " ").trim();
  return single.length > max ? single.slice(0, max) + " …" : single;
}

type DiffLine = { type: "ctx" | "add" | "del"; text: string };

/** Lightweight LCS line diff between two strings. */
function lineDiff(oldStr: string, newStr: string): DiffLine[] {
  const a = oldStr.split("\n");
  const b = newStr.split("\n");
  if (a.length > 200 || b.length > 200) {
    return [
      ...a.map((text) => ({ type: "del" as const, text })),
      ...b.map((text) => ({ type: "add" as const, text })),
    ];
  }
  const n = a.length;
  const m = b.length;
  const dp: number[][] = Array.from({ length: n + 1 }, () => new Array(m + 1).fill(0));
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      dp[i][j] = a[i] === b[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
    }
  }
  const out: DiffLine[] = [];
  let i = 0;
  let j = 0;
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      out.push({ type: "ctx", text: a[i] });
      i++;
      j++;
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      out.push({ type: "del", text: a[i] });
      i++;
    } else {
      out.push({ type: "add", text: b[j] });
      j++;
    }
  }
  while (i < n) out.push({ type: "del", text: a[i++] });
  while (j < m) out.push({ type: "add", text: b[j++] });
  return out;
}

function DiffBlock({ diff }: { diff: DiffLine[] }) {
  return (
    <div style={{ margin: "6px 0" }}>
      {diff.map((d, i) => (
        <div key={i} className={`diff-line ${d.type}`}>
          <span className="diff-marker">{d.type === "add" ? "+" : d.type === "del" ? "-" : " "}</span>
          <span>{d.text || " "}</span>
        </div>
      ))}
    </div>
  );
}

function formatTokens(n: number): string {
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`;
  if (n >= 1_000) return `${(n / 1_000).toFixed(1)}k`;
  return String(n);
}

function formatDuration(ms?: number): string {
  if (!ms || ms < 0) return "";
  if (ms < 1000) return `${ms}ms`;
  const s = ms / 1000;
  if (s < 60) return `${s.toFixed(s < 10 ? 1 : 0)}s`;
  const m = Math.floor(s / 60);
  return `${m}m${Math.round(s % 60)}s`;
}

function formatCost(usd?: number): string {
  if (usd == null || !Number.isFinite(usd)) return "";
  return `$${usd < 0.01 && usd > 0 ? usd.toFixed(4) : usd.toFixed(2)}`;
}

/** The collapsible 「查看详情」 body: raw fields, diffs, thinking, usage. */
function ProcDetails({ message, basePath }: { message: Message; basePath?: string | null }) {
  const tools = message.tools ?? [];
  return (
    <div className="proc-details">
      {message.thinking?.trim() && (
        <div className="proc-detail-raw">{message.thinking.trim()}</div>
      )}
      {tools.map((t) => {
        const input = (t.input ?? null) as Record<string, unknown> | null;
        const oldS = input && typeof input.old_string === "string" ? input.old_string : null;
        const newS = input && typeof input.new_string === "string" ? input.new_string : null;
        const writeContent = t.name.toLowerCase() === "write" && input && typeof input.content === "string" ? (input.content as string) : null;
        return (
          <div key={t.id} style={{ marginBottom: 8 }}>
            <div style={{ color: "var(--text-2)" }}>
              {iconForTool(t.name)} {t.name}
            </div>
            {t.rawInput && (
              <div className="proc-detail-raw">{truncateText(stripBasePath(t.rawInput, basePath), 600)}</div>
            )}
            {oldS != null && newS != null && <DiffBlock diff={lineDiff(oldS, newS)} />}
            {writeContent != null && (
              <DiffBlock
                diff={writeContent
                  .split("\n")
                  .slice(0, 200)
                  .map((text) => ({ type: "add" as const, text }))}
              />
            )}
            {t.result && (
              <div className="proc-detail-raw">{truncateText(stripBasePath(t.result, basePath), 400)}</div>
            )}
          </div>
        );
      })}
      {message.usage && (
        <div className="proc-usage">
          <span className="stat-chip">↑ <b>{formatTokens(message.usage.inputTokens)}</b></span>
          {message.usage.cacheReadTokens > 0 && (
            <span className="stat-chip">cache <b>{formatTokens(message.usage.cacheReadTokens)}</b></span>
          )}
          <span className="stat-chip">↓ <b>{formatTokens(message.usage.outputTokens)}</b></span>
          {message.usage.costUsd != null && (
            <span className="stat-chip"><b>{formatCost(message.usage.costUsd)}</b></span>
          )}
          {message.usage.durationMs != null && (
            <span className="stat-chip"><b>{formatDuration(message.usage.durationMs)}</b></span>
          )}
          {message.thinkingTokens ? (
            <span className="stat-chip">think <b>{formatTokens(message.thinkingTokens)}</b></span>
          ) : null}
          {message.usage.model && (
            <span className="stat-chip"><b>{message.usage.model}</b></span>
          )}
        </div>
      )}
    </div>
  );
}

function ProcessCard({
  message,
  basePath,
  onOpenPreview,
}: {
  message: Message;
  basePath?: string | null;
  onOpenPreview: (t: PreviewRequest) => void;
}) {
  const { t } = useTranslation();
  const tools = useMemo(() => message.tools ?? [], [message.tools]);
  const running = tools.some((s) => s.status === "running");
  // B2 (spec §3.1): the turn broke off with steps still open. The head goes
  // neutral-interrupted with the completed count; the open steps themselves
  // freeze as「已中断」rows (no spinner, no red), and stay that way unless the
  // model re-issues the work on resume — re-issued steps arrive as fresh
  // running rows below and follow the normal flow. B3 (designer observation
  // ①): an error-final turn with frozen steps renders the same interrupted
  // head, so the header never contradicts the「已中断」row markers.
  const doneCount = tools.filter((s) => s.status === "done" || s.status === "error").length;
  const interruptedHead = processHeadInterrupted(running, message.status, tools);
  const files = useMemo(() => filesTouched(tools), [tools]);

  // Steps start expanded so the user can follow along; collapse automatically
  // when the turn finishes.
  const [open, setOpen] = useState(true);
  const [showDetails, setShowDetails] = useState(false);
  const wasRunning = useRef(false);
  useEffect(() => {
    if (wasRunning.current && !running) setOpen(false);
    wasRunning.current = running;
  }, [running]);

  const seconds = message.usage?.durationMs ? formatDuration(message.usage.durationMs) : "";
  const meta: string[] = [];
  if (!running) {
    if (files.length > 0) meta.push(t("process.files", { n: files.length }));
    if (seconds) meta.push(t("process.seconds", { s: seconds.replace(/s$/, "") }));
  }

  return (
    <div className="proc">
      <button className="proc-head" onClick={() => setOpen((v) => !v)}>
        <span className={`pi${running ? "" : interruptedHead ? " interrupted" : " done"}`}>
          {running ? (
            <span className="st-spin" style={{ borderTopColor: "var(--accent)" }} />
          ) : interruptedHead ? (
            <InterruptedIcon />
          ) : (
            "✓"
          )}
        </span>
        <span className="proc-title">
          {running
            ? t("process.running")
            : interruptedHead
              ? `${t("process.interrupted")} · ${t("process.interruptedDone", { n: doneCount })}`
              : `${t("process.done", { n: tools.length })}${meta.length ? " · " + meta.join(" · ") : ""}`}
        </span>
        <span className="proc-chev">{open ? "▾" : "▸"}</span>
      </button>
      {open && (
        <>
          <div className="proc-steps">
            {tools.map((s) => (
              <div key={s.id} className={`proc-step ${s.status}`}>
                <span className="si">
                  {s.status === "running" ? (
                    <span className="st-spin" />
                  ) : s.status === "error" ? (
                    "✕"
                  ) : (
                    iconForTool(s.name)
                  )}
                </span>
                <span style={{ flexShrink: 0 }}>{t(`process.${verbKeyForTool(s.name)}`)}</span>
                {toolFilePath(s) && (
                  <button
                    className="st-target"
                    style={{
                      background: "none",
                      border: "none",
                      padding: 0,
                      cursor: isPreviewableFile(toolFilePath(s)!) ? "pointer" : "default",
                      color: isPreviewableFile(toolFilePath(s)!) ? "var(--text-2)" : "var(--text-3)",
                    }}
                    onClick={() => {
                      const p = toolFilePath(s)!;
                      if (isPreviewableFile(p)) onOpenPreview({ kind: "file", path: p });
                    }}
                  >
                    {basename(toolFilePath(s)!)}
                  </button>
                )}
                {!toolFilePath(s) && s.rawInput && (
                  <span className="st-target">{truncateText(stripBasePath(s.rawInput, basePath), 60)}</span>
                )}
                {s.status === "error" && (
                  <span style={{ color: "var(--danger)", fontSize: 11, flexShrink: 0 }}>✕</span>
                )}
                {s.status === "interrupted" && (
                  <span className="st-int">{t("process.stepInterrupted")}</span>
                )}
              </div>
            ))}
          </div>
          {files.length > 0 && (
            <div className="fchips">
              {files.map((p) => (
                <button
                  key={p}
                  className="fchip"
                  onClick={() => {
                    if (isPreviewableFile(p)) onOpenPreview({ kind: "file", path: p });
                  }}
                >
                  📄 {basename(p)}
                </button>
              ))}
            </div>
          )}
        </>
      )}
      <div style={{ padding: "0 14px 10px" }}>
        <button className="proc-details-toggle" onClick={() => setShowDetails((v) => !v)}>
          {showDetails ? t("process.hideDetails") : t("process.details")}
        </button>
      </div>
      {showDetails && <ProcDetails message={message} basePath={basePath} />}
    </div>
  );
}

// ---------------------------------------------------------------------------
// File card (spec §4.4) — an agent-written file as a tappable card
// ---------------------------------------------------------------------------

function fileEmoji(name: string): string {
  const ext = name.split(".").pop()?.toLowerCase() ?? "";
  if (["png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp"].includes(ext)) return "🖼";
  if (["md", "markdown", "txt"].includes(ext)) return "📝";
  if (["json", "yaml", "yml", "toml"].includes(ext)) return "🧾";
  if (["ts", "tsx", "js", "jsx", "py", "rs", "go", "java", "c", "cpp", "h", "rb", "php", "sh"].includes(ext))
    return "📄";
  if (["html", "htm", "css"].includes(ext)) return "🌐";
  return "📦";
}

function FileCard({
  path,
  onOpenPreview,
}: {
  path: string;
  onOpenPreview: (t: PreviewRequest) => void;
}) {
  const { t } = useTranslation();
  const name = basename(path);
  const ext = name.includes(".") ? name.split(".").pop()!.toUpperCase() : "";

  const shareOrOpen = useCallback(() => {
    // Web Share on Android can hand the file itself to other apps; elsewhere,
    // reveal it via the system handler.
    const share = (navigator as Navigator & { share?: (d: { title?: string }) => Promise<void> }).share;
    if (typeof share === "function") {
      void share.call(navigator, { title: name }).catch(() => void shellOpen(path));
    } else {
      void shellOpen(path);
    }
  }, [path, name]);

  return (
    <div className="filecard">
      <div className="fi">{fileEmoji(name)}</div>
      <div className="fmeta">
        <div className="fname">{name}</div>
        <div className="fsub">{ext || "—"}</div>
      </div>
      <div className="factions">
        <button
          className="btn btn-sm"
          onClick={() => onOpenPreview({ kind: "file", path })}
        >
          {t("preview.title")}
        </button>
        <button className="btn btn-ghost btn-sm" onClick={shareOrOpen}>
          {t("common.share")}
        </button>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------------------
// Markdown with theme-aware code highlighting
// ---------------------------------------------------------------------------

/** Track the resolved data-theme so code blocks follow light/dark. */
function useCodeTheme(): "dark" | "light" {
  const read = useCallback(
    () =>
      (typeof document !== "undefined" &&
        document.documentElement.getAttribute("data-theme")) === "light"
        ? "light"
        : "dark",
    [],
  );
  const [theme, setTheme] = useState<"dark" | "light">(read);
  useEffect(() => {
    if (typeof MutationObserver === "undefined") return;
    const obs = new MutationObserver(() => setTheme(read()));
    obs.observe(document.documentElement, {
      attributes: true,
      attributeFilter: ["data-theme"],
    });
    return () => obs.disconnect();
  }, [read]);
  return theme;
}

// ---------------------------------------------------------------------------
// The bubble
// ---------------------------------------------------------------------------

/** 16×16 single-color「断开的流」icon for the interrupted strip (spec §2). */
function InterruptedIcon() {
  return (
    <svg width="16" height="16" viewBox="0 0 16 16" fill="none" aria-hidden="true">
      <path d="M1.5 8h5" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
      <path d="M10.5 8h4" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" opacity="0.55" />
      <path d="M6.8 10.6 9.2 5.4" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
    </svg>
  );
}

function MessageBubbleImpl({ message, basePath, onOpenPreview, onRetry, onDelete, onRegenerate, showHint, onContinue, resumePrefix }: MessageBubbleProps) {
  const { t } = useTranslation();
  const isUser = message.role === "user";
  const isStreaming = !isUser && message.status === "streaming";
  const isInterrupted = !isUser && message.status === "interrupted";
  // B2: this bubble is being resumed and the first token has not landed yet —
  // the fixed-height「正在接着写…」strip shows in place of the content change;
  // it hides itself as soon as content grows past the seed prefix.
  const isResuming =
    !isUser &&
    isStreaming &&
    resumePrefix !== undefined &&
    message.content === resumePrefix;
  // PO 口径 (2026-12-28 决议 #4): an interrupted reply with no body at all
  // uses the existing red error block — no「已中断（无内容）」variant. Load
  // settlement (lib/recovery.ts) already routes those to "error"; this keeps
  // the rule true at render time as well.
  const isError =
    message.status === "error" || (isInterrupted && !message.content);
  // B2 (v1.2 追加①): the no-body failure block no longer falls back to the
  // generic service-down wording — it says the reply broke off and points at
  // 「继续」, whether it came from an interruption or a one-token failure.
  const failureLine = message.failureText ?? t("modelError.interrupted");
  const codeTheme = useCodeTheme();

  const markdownComponents = useMemo(
    () => ({
      a({ href, children, ...props }: ComponentPropsWithoutRef<"a"> & { href?: string }) {
        if (typeof href === "string" && /^https?:\/\//i.test(href)) {
          return (
            <a
              href={href}
              onClick={(e) => {
                e.preventDefault();
                onOpenPreview({ kind: "url", url: href });
              }}
              {...props}
            >
              {children}
            </a>
          );
        }
        return <a href={href} {...props}>{children}</a>;
      },
      code({
        className,
        children,
        ...props
      }: ComponentPropsWithoutRef<"code"> & { className?: string }) {
        const match = /language-(\w+)/.exec(className || "");
        const codeString = String(children).replace(/\n$/, "");

        if (match) {
          return (
            <div className="code-block-wrapper">
              <div className="code-block-header">
                <span>{match[1]}</span>
                <CopyButton text={codeString} />
              </div>
              <SyntaxHighlighter
                style={codeTheme === "light" ? oneLight : oneDark}
                language={match[1]}
                PreTag="div"
                customStyle={{
                  margin: 0,
                  borderRadius: 0,
                  fontSize: "13px",
                  lineHeight: "20px",
                  overflowX: "auto",
                  maxWidth: "100%",
                }}
              >
                {codeString}
              </SyntaxHighlighter>
            </div>
          );
        }

        return (
          <code className={className} {...props}>
            {children}
          </code>
        );
      },
    }),
    [onOpenPreview, codeTheme],
  );

  // Files the agent wrote/edited this turn → file cards above the reply.
  const writtenFiles = useMemo(() => {
    if (isUser) return [];
    return (message.tools ?? [])
      .filter(
        (s) =>
          ["write", "edit", "multiedit", "notebookedit"].includes(s.name.toLowerCase()) &&
          s.status === "done",
      )
      .map((s) => toolFilePath(s))
      .filter((p): p is string => !!p)
      .filter((p, i, arr) => arr.indexOf(p) === i);
  }, [isUser, message.tools]);

  const actions = (
    <div className={`msg-actions${isError ? " show" : ""}`}>
      <button className="msg-action-btn" onClick={() => copyText(message.content)}>
        {t("common.copy")}
      </button>
      {/* User bubble「重试」stays as-is (PO decision 5). On assistant bubbles
          the old highlighted retry is REPLACED by the degraded action-row
          「重新回答」(spec §2.1 / §5) — plain sibling styling, no accent. */}
      {isUser && onRetry && (
        <button className="msg-action-btn" onClick={onRetry}>
          {t("common.retry")}
        </button>
      )}
      {!isUser && onRegenerate && (
        <button className="msg-action-btn" onClick={onRegenerate}>
          {t("recovery.restart")}
        </button>
      )}
      {onDelete && (
        <button className="msg-action-btn" onClick={onDelete}>
          {t("common.delete")}
        </button>
      )}
    </div>
  );

  if (isUser) {
    return (
      <div className="msg-user">
        {message.images && message.images.length > 0 && (
          <div style={{ display: "flex", flexWrap: "wrap", gap: 6, marginBottom: message.content ? 6 : 0 }}>
            {message.images.map((p) => (
              <img
                key={p}
                src={convertFileSrc(p)}
                alt={p.split(/[/\\]/).pop() ?? p}
                className="thumb"
              />
            ))}
          </div>
        )}
        {message.content && <UserContent content={message.content} />}
        {actions}
      </div>
    );
  }

  return (
    <div className="msg-ai">
      {message.tools && message.tools.length > 0 && (
        <ProcessCard message={message} basePath={basePath} onOpenPreview={onOpenPreview} />
      )}

      {writtenFiles.map((p) => (
        <FileCard key={p} path={p} onOpenPreview={onOpenPreview} />
      ))}

      {isError ? (
        <div className="msg-err">
          {message.content ? (
            <span style={{ whiteSpace: "pre-wrap" }}>{message.content}</span>
          ) : (
            <>
              <span style={{ whiteSpace: "pre-wrap" }}>{failureLine}</span>
              {onContinue && (
                <button className="btn-continue" onClick={onContinue}>
                  {t("recovery.continue")}
                </button>
              )}
            </>
          )}
        </div>
      ) : (
        <>
          <div className={`markdown-body${isStreaming ? " streaming-cursor" : ""}`}>
            <ReactMarkdown
              remarkPlugins={[remarkGfm]}
              rehypePlugins={[rehypeRaw]}
              components={markdownComponents}
            >
              {message.content || (isStreaming ? "" : "\u00a0")}
            </ReactMarkdown>
          </div>

          {isResuming && (
            <div className="resuming-strip">
              <span className="st-spin" style={{ borderTopColor: "var(--accent)" }} />
              <span>{t("recovery.resuming")}</span>
            </div>
          )}

          {isInterrupted && (
            <div className="interrupt-strip">
              <span className="ic"><InterruptedIcon /></span>
              <span className="t">
                {t("recovery.interruptedTitle")}
                {showHint && <small>{t("recovery.interruptedHint")}</small>}
              </span>
              {onContinue && (
                <button className="btn-continue" onClick={onContinue}>
                  {t("recovery.continue")}
                </button>
              )}
            </div>
          )}
        </>
      )}

      {actions}
    </div>
  );
}

/**
 * Memoized so a streaming flush re-renders only the active (last) message.
 */
const MessageBubble = memo(MessageBubbleImpl);

export default MessageBubble;
