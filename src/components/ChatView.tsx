import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import type { Conversation, PreviewRequest } from "../types";
import { nearestUserBefore, restartTargetMessage, continueTargetMessage } from "../lib/recovery";
import MessageBubble from "./MessageBubble";

interface ChatViewProps {
  conversation: Conversation | null;
  isGenerating: boolean;
  /** The working directory — hidden from the UI, only used to strip absolute
   *  path prefixes out of displayed tool details. */
  basePath?: string | null;
  onOpenPreview: (req: PreviewRequest) => void;
  onRetryMessage: (convId: string, userMsgId: string) => void;
  onDeleteMessage: (convId: string, messageId: string) => void;
  /** B2 一键继续: resume an interrupted / failed-empty assistant bubble. */
  onContinueMessage?: (convId: string, messageId: string) => void;
  /** B2: convId → the bubble currently being resumed (id + seed prefix), so
   *  that bubble can show its own「正在接着写…」strip. */
  resumeMap?: Record<string, { messageId: string; prefix: string }>;
  onSuggestion: (text: string) => void;
}

/** Empty-chat suggestions; the visible text is the inserted text (i18n'd). */
const SUGGESTIONS: { icon: string; key: string }[] = [
  { icon: "🗂", key: "sugg1" },
  { icon: "✍️", key: "sugg2" },
  { icon: "📝", key: "sugg3" },
  { icon: "🔍", key: "sugg4" },
];

/** The chat flow: messages, empty state, auto-follow scroll, jump-to-bottom. */
export default function ChatView({
  conversation,
  isGenerating,
  basePath,
  onOpenPreview,
  onRetryMessage,
  onDeleteMessage,
  onContinueMessage,
  resumeMap,
  onSuggestion,
}: ChatViewProps) {
  const { t } = useTranslation();
  const scrollRef = useRef<HTMLDivElement>(null);
  // Auto-follow: stick to the bottom while the user is there; any manual
  // scroll-up pauses following until they return to the bottom.
  const followRef = useRef(true);
  const [showJump, setShowJump] = useState(false);

  const messages = useMemo(() => conversation?.messages ?? [], [conversation]);

  // Design spec §2 (v1.2): among interrupted messages in one conversation,
  // only the MOST RECENT one shows the「内容已保留…」hint line; earlier ones
  // show the title only, to reduce noise.
  const lastInterruptedIdx = useMemo(
    () =>
      messages.findLastIndex(
        (m) => m.role === "assistant" && m.status === "interrupted",
      ),
    [messages],
  );

  // B2: the「继续」entry hangs on interrupted bubbles and on failure blocks
  // with no body — but only while this conversation is not already generating
  // (one turn at a time; the entry reappears as soon as the turn settles).
  // Story X (2026-12-30): ONLY the conversation's last message qualifies —
  // continuing an older bubble would silently cut the newer turns after it
  // out of the engine's transcript (the UI keeps showing them), so the entry
  // is not offered there.「重新回答」keeps its own rules (restartTargetMessage).
  const convId = conversation?.id ?? "";
  const resumeTarget = resumeMap?.[convId];
  const continueId = continueTargetMessage(messages, isGenerating);

  // B3 重新回答 (design spec §2.1, PO decision e448): the degraded regenerate
  // entry hangs only on the most recent failed reply, and only while it is
  // still the last message of the conversation (regenerating an older one
  // would discard the newer turns after it). Hidden while generating, same
  // rule as「继续」.
  const restartId = useMemo(
    () => (isGenerating ? null : restartTargetMessage(messages)),
    [messages, isGenerating],
  );

  const scrollToBottom = useCallback((smooth = false) => {
    const el = scrollRef.current;
    if (!el) return;
    el.scrollTo({ top: el.scrollHeight, behavior: smooth ? "smooth" : "auto" });
  }, []);

  const handleScroll = useCallback(() => {
    const el = scrollRef.current;
    if (!el) return;
    const nearBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
    followRef.current = nearBottom;
    setShowJump(!nearBottom);
  }, []);

  // Keep pinned to the bottom while streaming / messages arrive — unless the
  // user scrolled up (followRef false).
  useEffect(() => {
    if (followRef.current) scrollToBottom();
  }, [messages, isGenerating, scrollToBottom]);

  // New conversation → start following again. The programmatic scroll below
  // fires the scroll handler, which also clears the jump button.
  useEffect(() => {
    followRef.current = true;
    scrollToBottom();
  }, [conversation?.id, scrollToBottom]);

  const isEmpty = messages.length === 0;

  return (
    <div style={{ position: "relative", flex: 1, minHeight: 0, display: "flex" }}>
      <div
        ref={scrollRef}
        onScroll={handleScroll}
        className="flex-1 overflow-y-auto"
        style={{ padding: "16px 16px 8px" }}
      >
        {isEmpty ? (
          <div className="empty-wrap">
            <div className="empty-logo brand-gradient">
              <img
                src={new URL("../assets/icon.svg", import.meta.url).href}
                alt=""
                style={{ width: 32, height: 32 }}
              />
            </div>
            <div className="empty-title">{t("chat.emptyTitle")}</div>
            <div className="sugg-grid">
              {SUGGESTIONS.map((s) => (
                <button
                  key={s.key}
                  className="sugg"
                  onClick={() => onSuggestion(t(`chat.${s.key}`))}
                >
                  <span className="si">{s.icon}</span>
                  <span>{t(`chat.${s.key}`)}</span>
                </button>
              ))}
            </div>
          </div>
        ) : (
          <div style={{ maxWidth: 760, margin: "0 auto", width: "100%" }}>
            {messages.map((m, idx) => {
              // B3: the regenerate target gets the entry; its round's original
              // prompt is the nearest user message before it.
              const isRestartTarget = restartId != null && m.id === restartId;
              const restartUser = isRestartTarget ? nearestUserBefore(messages, idx) : null;
              return (
                <div
                  key={m.id}
                  className={`msg-row message-slide-in ${
                    m.role === "user" ? "msg-user-row" : ""
                  }`}
                >
                  <MessageBubble
                    message={m}
                    basePath={basePath}
                    showHint={idx === lastInterruptedIdx}
                    onOpenPreview={onOpenPreview}
                    onRetry={
                      m.role === "user"
                        ? () => onRetryMessage(conversation?.id ?? "", m.id)
                        : undefined
                    }
                    onRegenerate={
                      isRestartTarget && restartUser
                        ? () => onRetryMessage(conversation?.id ?? "", restartUser.id)
                        : undefined
                    }
                    onDelete={() => onDeleteMessage(conversation?.id ?? "", m.id)}
                    onContinue={
                      m.id === continueId
                        ? () => onContinueMessage?.(conversation?.id ?? "", m.id)
                        : undefined
                    }
                    resumePrefix={
                      resumeTarget?.messageId === m.id ? resumeTarget.prefix : undefined
                    }
                  />
                </div>
              );
            })}
            {isGenerating && messages.length > 0 && (
              <div style={{ height: 8 }} />
            )}
          </div>
        )}
      </div>
      {showJump && !isEmpty && (
        <button className="jump-btn" onClick={() => { followRef.current = true; scrollToBottom(true); }}>
          ↓ {t("chat.backToBottom")}
        </button>
      )}
    </div>
  );
}
