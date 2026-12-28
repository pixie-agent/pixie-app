/**
 * 远程办公（控制端）：粘贴配对链接 / 扫码连接 → 内嵌 /view 页面（同源 iframe，远程画面与操作都在页面里）。
 *
 * 平台事实（实测/读 wry 0.55 源码得出，见 docs）：
 *  · Tauri Android 多窗口不可用——新建 WebviewWindow 会替换主界面 webview；所以远程画面嵌在主 webview 里。
 *  · Android WebView 的 HTML5 requestFullscreen 被 wry 压掉——「全屏」走 MainActivity 暴露的
 *    PixieAndroid.enterImmersive()/exitImmersive()（沉浸式：隐藏系统栏）。页面自己的全屏按钮在
 *    Android 上没有效果，不报错。
 *  · 返回键：MainActivity 里注册的回调先问 window.__pixieRemoteBackHook——这里在扫码层/会话期间挂上：
 *    扫码层开着先关扫码；全屏时先退全屏，否则关会话（模拟「先退全屏再关窗口」）；都不在则交给默认行为。
 *  · 剪贴板 / 取文件：页面里的 /remote-view/bridge.js 转发到 PixieAndroid（MainActivity @JavascriptInterface），
 *    只在用户手势里读写剪贴板；落盘只写 APP 自己的外部目录，不申请任何系统权限。
 *  · 扫码：WebView getUserMedia + jsQR（纯 JS，不依赖 GMS）；相机权限申请由 wry 的
 *    onPermissionRequest（VIDEO_CAPTURE→CAMERA）完成。相机只在扫码层打开期间使用，关闭即释放；
 *    页面退后台也会停流关层。
 *
 * 安全规矩（必须守住）：相机权限是 App 级的——wry 0.55 的 onPermissionRequest 不看来源，
 * 用户给过一次 CAMERA 后，这个 WebView 里任何页面、任何 frame 调 getUserMedia 都不再弹窗、
 * 直接拿到相机。所以这个 WebView 里不许加载第三方网页脚本；/view 只能用 App 自带的本地副本
 * （buildViewUrl 是同源相对路径）；不要把主 WebView 导航到远程地址。改动涉及加载外部内容时先重新评估这条。
 */

import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { PairLinkError, buildViewUrl, parsePairLink, readClipboardForPaste } from "../lib/remotePair";
import type { PairTarget } from "../lib/remotePair";
import { isImeEnter, noteCompositionEnd } from "../lib/imeEnterGuard";
import QrScanner from "./QrScanner";

interface RemoteOfficeProps {
  onClose: () => void;
}

interface Toast {
  id: number;
  text: string;
}

/** Android 侧桥（MainActivity.kt 暴露）；桌面/浏览器冒烟测试里由测试桩提供。 */
interface PixieAndroidBridge {
  enterImmersive?: () => void;
  exitImmersive?: () => void;
}

function androidBridge(): PixieAndroidBridge | null {
  return (window as unknown as { PixieAndroid?: PixieAndroidBridge }).PixieAndroid ?? null;
}

export default function RemoteOffice({ onClose }: RemoteOfficeProps) {
  const { t } = useTranslation();
  const [input, setInput] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  /** 当前会话的解析结果；非空 = 全屏覆盖层（iframe）打开。 */
  const [target, setTarget] = useState<PairTarget | null>(null);
  const [immersive, setImmersive] = useState(false);
  /** 扫码覆盖层打开中（打开期间返回键先关它，关掉即释放相机——见 QrScanner）。 */
  const [scanning, setScanning] = useState(false);
  const [toasts, setToasts] = useState<Toast[]>([]);
  const toastSeq = useRef(0);

  const pushToast = useCallback((text: string) => {
    const id = ++toastSeq.current;
    setToasts((prev) => [...prev.slice(-2), { id, text }]);
    setTimeout(() => setToasts((prev) => prev.filter((toast) => toast.id !== id)), 6000);
  }, []);

  // 页面（bridge.js）postMessage 过来的事件：文件存好了 → 我们的文案提示（页面自己的提示是写死的「下载/P2P Screen」）。
  useEffect(() => {
    const onMessage = (ev: MessageEvent) => {
      const data = ev.data as { source?: string; type?: string; data?: { name?: string } } | null;
      if (!data || data.source !== "pixie-remote-view") return;
      if (data.type === "file-saved") {
        pushToast(t("remote.saved", { name: data.data?.name ?? "" }));
      }
    };
    window.addEventListener("message", onMessage);
    return () => window.removeEventListener("message", onMessage);
  }, [pushToast, t]);

  const exitImmersive = useCallback(() => {
    androidBridge()?.exitImmersive?.();
    setImmersive(false);
  }, []);

  const enterImmersive = useCallback(() => {
    androidBridge()?.enterImmersive?.();
    setImmersive(true);
  }, []);

  // 返回键钩子（MainActivity 的 OnBackPressedCallback 调用）：扫码层开着先关扫码，
  // 其次全屏先退全屏，再关会话。都不在则交给默认行为。
  useEffect(() => {
    if (!target && !scanning) return;
    const w = window as unknown as { __pixieRemoteBackHook?: () => boolean };
    w.__pixieRemoteBackHook = () => {
      if (scanning) {
        setScanning(false);
        return true;
      }
      if (immersive) {
        exitImmersive();
        return true;
      }
      setTarget(null);
      return true;
    };
    return () => {
      delete w.__pixieRemoteBackHook;
    };
  }, [target, scanning, immersive, exitImmersive]);

  // 卸载时确保退出沉浸式（断开/返回键路径已经各自退出）。
  useEffect(() => () => androidBridge()?.exitImmersive?.(), []);

  const connect = useCallback(async () => {
    setError(null);
    setBusy(true);
    try {
      const parsed = await parsePairLink(input);
      setTarget(parsed);
    } catch (err) {
      if (err instanceof PairLinkError) setError(t(`remote.errors.${err.code}`));
      else setError(t("remote.errors.bad-url"));
    } finally {
      setBusy(false);
    }
  }, [input, t]);

  const pasteFromClipboard = useCallback(async () => {
    const text = await readClipboardForPaste();
    if (text.trim()) {
      setInput(text.trim());
      setError(null);
    }
  }, []);

  // 扫码结果：复用与粘贴链接完全相同的解析（remote_parse_pair_link，Rust 侧 17 个单测）。
  // 解析成功直接进会话（等价于粘贴+连接）；不是配对链接只提示，不崩、不卡界面。
  const handleScanResult = useCallback(async (text: string) => {
    setScanning(false);
    const trimmed = text.trim();
    if (!trimmed) {
      setError(t("remote.errors.not-pair-qr"));
      return;
    }
    setError(null);
    setBusy(true);
    try {
      const parsed = await parsePairLink(trimmed);
      setTarget(parsed);
    } catch (err) {
      // 扫码场景不细分错误码：一律「这不是配对二维码」，输入框保留原文方便排查。
      void err;
      setError(t("remote.errors.not-pair-qr"));
      setInput(trimmed);
    } finally {
      setBusy(false);
    }
  }, [t]);

  const disconnect = useCallback(() => {
    exitImmersive();
    setTarget(null);
  }, [exitImmersive]);

  const sessionTitle = target
    ? target.host_name || target.origin
    : "";

  return (
    <div className="settings-enter flex flex-col flex-1 min-h-0 bg-[var(--bg-secondary)]">
      {/* Header（与设置页同款） */}
      <div className="shrink-0 flex items-center justify-between px-5 py-4 border-b border-[var(--border-color)]">
        <h2 className="text-base font-semibold text-[var(--text-primary)]">{t("remote.title")}</h2>
        <button
          onClick={onClose}
          className="p-1.5 rounded-lg hover:bg-[var(--bg-tertiary)] text-[var(--text-secondary)] transition-colors"
          aria-label={t("common.close")}
        >
          <svg width="18" height="18" viewBox="0 0 18 18" fill="none">
            <path d="M4 4L14 14M14 4L4 14" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
          </svg>
        </button>
      </div>

      <div className="flex-1 overflow-y-auto p-5 space-y-6">
        {/* 连接表单 */}
        <section className="space-y-3">
          <p className="text-xs text-[var(--text-secondary)] leading-relaxed">{t("remote.pasteHint")}</p>
          <div className="flex gap-2">
            <textarea
              value={input}
              onChange={(ev) => setInput(ev.target.value)}
              onKeyDown={(ev) => {
                if (ev.key === "Enter" && !ev.shiftKey) {
                  // IME 组字回车不算提交（含 compositionend 后紧随的确认回车，见 imeEnterGuard）。
                  if (isImeEnter(ev.currentTarget, ev.nativeEvent, performance.now())) {
                    ev.preventDefault();
                    return;
                  }
                  ev.preventDefault();
                  void connect();
                }
              }}
              onCompositionEnd={(ev) => noteCompositionEnd(ev.currentTarget, performance.now())}
              rows={3}
              placeholder={t("remote.placeholder")}
              className="flex-1 min-w-0 bg-[var(--bg-primary)] border border-[var(--border-color)] rounded-lg px-3 py-2 text-xs text-[var(--text-primary)] placeholder-[var(--text-secondary)] outline-none focus:border-[var(--accent)] transition-colors resize-none break-all"
            />
            <div className="shrink-0 self-start flex flex-col gap-2">
              <button
                type="button"
                onClick={() => void pasteFromClipboard()}
                className="px-3 py-2 rounded-lg bg-[var(--bg-tertiary)] hover:opacity-90 text-[var(--text-secondary)] hover:text-[var(--text-primary)] text-xs font-medium transition-colors"
              >
                {t("remote.paste")}
              </button>
              <button
                type="button"
                onClick={() => {
                  setError(null);
                  setScanning(true);
                }}
                className="px-3 py-2 rounded-lg bg-[var(--bg-tertiary)] hover:opacity-90 text-[var(--text-secondary)] hover:text-[var(--text-primary)] text-xs font-medium transition-colors flex items-center justify-center gap-1.5"
              >
                <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
                  <path d="M3 7V5a2 2 0 0 1 2-2h2M17 3h2a2 2 0 0 1 2 2v2M21 17v2a2 2 0 0 1-2 2h-2M7 21H5a2 2 0 0 1-2-2v-2M3 12h18" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
                </svg>
                {t("remote.scan")}
              </button>
            </div>
          </div>
          {error && <p className="text-xs text-red-400">{error}</p>}
          <button
            type="button"
            onClick={() => void connect()}
            disabled={busy || !input.trim()}
            className="w-full flex items-center justify-center gap-2 px-3 py-2.5 rounded-lg bg-[var(--accent)] hover:bg-[var(--accent-hover)] text-white text-xs font-medium transition-colors disabled:opacity-40 disabled:cursor-not-allowed"
          >
            {busy && (
              <span className="w-3.5 h-3.5 border-2 border-white/40 border-t-white rounded-full animate-spin" />
            )}
            {t("remote.connect")}
          </button>
        </section>

        {/* 使用说明 */}
        <section className="border border-[var(--border-color)] rounded-xl p-4 space-y-2 bg-[var(--bg-primary)]">
          <h3 className="text-xs font-semibold text-[var(--text-primary)]">{t("remote.helpTitle")}</h3>
          <p className="text-[11px] text-[var(--text-secondary)] leading-relaxed">{t("remote.helpStep1")}</p>
          <p className="text-[11px] text-[var(--text-secondary)] leading-relaxed">{t("remote.helpStep2")}</p>
          <p className="text-[11px] text-[var(--text-secondary)] leading-relaxed">{t("remote.helpStep3")}</p>
        </section>
      </div>

      {/* 扫码覆盖层：开着期间返回键先关它（见返回键钩子），关掉即停相机流。 */}
      {scanning && (
        <QrScanner
          onResult={(text) => void handleScanResult(text)}
          onClose={() => setScanning(false)}
        />
      )}

      {/* 远程画面：全屏覆盖层 + 同源 iframe。sessionTitle 用 key 稳定住（不随输入变化重建）。 */}
      {target && (
        <div className="fixed inset-0 z-[60] bg-black flex flex-col">
          {/* 应用级控制条：页面自己的工具栏在 iframe 里；这一条是「窗口」级的退出口 */}
          <div className="shrink-0 flex items-center gap-2 px-3 h-10 bg-black/80 text-white/90 text-xs select-none">
            <span className="min-w-0 truncate opacity-80">{sessionTitle}</span>
            <span className="flex-1" />
            <button
              type="button"
              onClick={() => (immersive ? exitImmersive() : enterImmersive())}
              className="px-2.5 py-1.5 rounded-md bg-white/10 hover:bg-white/20 transition-colors"
              title={immersive ? t("remote.exitFullscreen") : t("remote.fullscreen")}
            >
              {immersive ? t("remote.exitFullscreen") : t("remote.fullscreen")}
            </button>
            <button
              type="button"
              onClick={disconnect}
              className="px-2.5 py-1.5 rounded-md bg-red-500/70 hover:bg-red-500/90 transition-colors"
            >
              {t("remote.disconnect")}
            </button>
          </div>
          <iframe
            key={`${target.room}-${target.guest || target.token || "room"}`}
            src={buildViewUrl(target)}
            title={t("remote.title")}
            className="flex-1 w-full bg-black"
            allow="autoplay; fullscreen; clipboard-read; clipboard-write"
            referrerPolicy="no-referrer"
          />
          {/* 事件提示（文件已保存等） */}
          <div className="pointer-events-none fixed bottom-6 left-0 right-0 z-[70] flex flex-col items-center gap-2 px-6">
            {toasts.map((toast) => (
              <div
                key={toast.id}
                className="max-w-full px-4 py-2 rounded-lg bg-black/80 text-white text-xs shadow-lg break-all"
              >
                {toast.text}
              </div>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}
