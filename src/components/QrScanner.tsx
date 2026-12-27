/**
 * 扫码连接覆盖层：打开后置相机（WebView getUserMedia），jsQR 逐帧解码，识别到内容回调后立即关闭。
 *
 * 平台事实（读 wry 0.55 生成代码得出）：
 *  · Android WebView 的 getUserMedia 走 RustWebChromeClient.onPermissionRequest——它已实现
 *    VIDEO_CAPTURE → CAMERA 运行时权限授权，成功 grant、被拒 deny（页面收到 NotAllowedError）。
 *    所以相机权限申请不需要任何原生新代码，manifest 声明 CAMERA 即可。
 *  · jsQR 是纯 JS 解码器（Apache-2.0，~40KB），不依赖谷歌服务；GMS 缺失的手机同样可用
 *    （Chromium 内置 BarcodeDetector 在无 GMS 设备上不可用，故不采用）。
 *
 * 安全规矩（必须守住）：相机权限是 App 级的——wry 0.55 的 onPermissionRequest 不看来源，
 * 用户给过一次 CAMERA 之后，这个 WebView 里任何页面、任何 frame 调 getUserMedia 都不再弹窗、
 * 直接拿到相机。因此这个 WebView 里不许加载第三方网页脚本；/view 只能用 App 自带的本地副本；
 * 不要把主 WebView 导航到远程地址。改动涉及加载外部内容时先重新评估这条。
 *
 * 隐私：相机流只在本页 canvas 里解码，不拍照、不存图、不上传；组件卸载/关闭即 stop 所有轨道释放相机；
 * 页面 hidden（visibilitychange）同样立即停流停相机，但层不马上关：系统权限弹窗也会引起一瞬 hidden，
 * hidden 连续持续超过约 3 秒（用户真的离开）才关层，短暂的 hidden（弹窗）就地恢复——
 * 见下方 visibilitychange 处理和 src/lib/qrHiddenClose.ts（纯状态机，有单测）。
 */

import { useCallback, useEffect, useRef, useState } from "react";
import jsQR from "jsqr";
import { useTranslation } from "react-i18next";
import { qrHiddenInit, qrHiddenStep, QR_LAYER_HIDDEN_CLOSE_MS } from "../lib/qrHiddenClose";

interface QrScannerProps {
  /** 识别到二维码内容（已在组件内停掉相机流） */
  onResult: (text: string) => void;
  onClose: () => void;
}

type Phase = "starting" | "active" | "denied" | "failed";

/** Android 侧桥（MainActivity.kt 暴露）；桌面/浏览器冒烟测试里由测试桩提供。 */
function openAppSettings(): void {
  const android = (window as unknown as { PixieAndroid?: { openAppSettings?: () => void } }).PixieAndroid;
  try {
    android?.openAppSettings?.();
  } catch {
    /* 桥不可用时按钮退化为无效，不崩 */
  }
}

/** 解码节流与画质参数。
 *  · MAX_DECODE_SIDE：解码画布长边。此前 480 的做法在常用距离下把码压到 1-3 px/模块，低于 jsQR
 *    约 4 px/模块的识别门槛（模拟器基准实测，见 bench-part1），是「取流成功却解不出」的主因。
 *    提到 1280：720p 流零降采样，1080p 流按 1280 长边折算；模拟器实测 720p 全帧解码（dontInvert）
 *    约 29ms/帧，140ms 节流间隔内余量充足。
 *  · DECODE_INTERVAL_MS / DECODE_INTERVAL_MAX_MS：名义 140ms（≈7fps）。自适应慢机保护：按最近
 *    10 帧的平均解码耗时 ×2 调整间隔，夹在 [140,400]——慢机的 JS 引擎单帧可能慢好几倍，
 *    自动降帧避免占满主线程，快机维持原有节奏。每帧打一行纯数字耗时日志（无画面内容）。
 *  · FALLBACK_INTERVAL_MS：反色兜底节流（见解码循环内注释）。 */
const DECODE_INTERVAL_MS = 140;
const DECODE_INTERVAL_MAX_MS = 400;
const MAX_DECODE_SIDE = 1280;
/** 开扫 3 秒还没识别出来时，提示用户靠近（提示文案见 remote.scanHintCloser，三语言）。 */
const CLOSER_HINT_AFTER_MS = 3000;
/** 连续这么久没识别到，才在当前帧上做一次 attemptBoth 反色兜底（含正反两次扫描）。 */
const FALLBACK_INTERVAL_MS = 1000;

export default function QrScanner({ onResult, onClose }: QrScannerProps) {
  const { t } = useTranslation();
  const [phase, setPhase] = useState<Phase>("starting");
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const timerRef = useRef<number | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  /** 「靠近一点」提示的定时器；停止/卸载时清掉。 */
  const hintTimerRef = useRef<number | null>(null);
  const [showCloserHint, setShowCloserHint] = useState(false);
  /** 回调引用：解码循环/事件监听里拿最新值，不重启相机 effect（render 期间不写 ref，交给 effect）。 */
  const onResultRef = useRef(onResult);
  useEffect(() => {
    onResultRef.current = onResult;
  }, [onResult]);
  const onCloseRef = useRef(onClose);
  useEffect(() => {
    onCloseRef.current = onClose;
  }, [onClose]);
  /** 识别到一帧后立即收手，避免重复回调。 */
  const doneRef = useRef(false);

  const stopCamera = useCallback(() => {
    if (timerRef.current !== null) {
      window.clearInterval(timerRef.current);
      timerRef.current = null;
    }
    if (hintTimerRef.current !== null) {
      window.clearTimeout(hintTimerRef.current);
      hintTimerRef.current = null;
    }
    streamRef.current?.getTracks().forEach((track) => track.stop());
    streamRef.current = null;
    const video = videoRef.current;
    if (video) video.srcObject = null;
  }, []);

  useEffect(() => {
    let cancelled = false;

    const start = async () => {
      try {
        // 请求 1080p（ideal）：码在帧里的绝对像素更大，解码图 px/模块随之提高；不支持时相机自然回落。
        const stream = await navigator.mediaDevices.getUserMedia({
          video: { facingMode: { ideal: "environment" }, width: { ideal: 1920 }, height: { ideal: 1080 } },
          audio: false,
        });
        // cancelled：组件已卸载/已关闭；document.hidden：页面在后台（如权限弹窗顶上来时）。
        // 迟到的 getUserMedia 结果必须立刻停掉，不能出现「相机开着没人管」。
        if (cancelled || document.hidden) {
          stream.getTracks().forEach((track) => track.stop());
          return;
        }
        streamRef.current = stream;
        const video = videoRef.current;
        if (video) {
          video.srcObject = stream;
          try {
            await video.play();
          } catch {
            /* 自动播放被拦时用户点一下画面即可；不影响解码循环 */
          }
        }
        setPhase("active");

        // 扫码时手机通常离屏幕很近，试着切连续对焦；约束不被支持（多数桌面相机/模拟器）就忽略。
        // focusMode 来自 MediaStream Image Capture 规范，TS DOM 类型里还没有，需经 unknown 断言。
        void stream
          .getVideoTracks()[0]
          ?.applyConstraints({ advanced: [{ focusMode: "continuous" }] } as unknown as MediaTrackConstraints)
          .catch(() => {});

        // 开扫 3 秒还没识别出来，提示靠近（组件卸载/停止时一并清掉）。
        hintTimerRef.current = window.setTimeout(() => setShowCloserHint(true), CLOSER_HINT_AFTER_MS);

        // 解码循环：降采样 → jsQR。识别成功后停相机、停循环、回调。
        let lastFallbackMs = 0;
        let intervalMs = DECODE_INTERVAL_MS;
        let lastTickAt = 0;
        const recentCosts: number[] = [];
        const tick = () => {
          if (doneRef.current) return;
          const v = videoRef.current;
          if (!v || v.readyState < 2 || !v.videoWidth) return;
          const t0 = performance.now();
          // gap=与上一帧的实际间隔；first 表示本会话第一帧
          const gapMs = lastTickAt ? t0 - lastTickAt : null;
          lastTickAt = t0;
          const scale = Math.min(1, MAX_DECODE_SIDE / Math.max(v.videoWidth, v.videoHeight));
          const w = Math.max(1, Math.round(v.videoWidth * scale));
          const h = Math.max(1, Math.round(v.videoHeight * scale));
          let canvas = canvasRef.current;
          if (!canvas) {
            canvas = document.createElement("canvas");
            canvasRef.current = canvas;
          }
          if (canvas.width !== w || canvas.height !== h) {
            canvas.width = w;
            canvas.height = h;
          }
          const ctx = canvas.getContext("2d", { willReadFrequently: true });
          if (!ctx) return;
          ctx.drawImage(v, 0, 0, w, h);
          const image = ctx.getImageData(0, 0, w, h);
          // 默认只扫标准极性（黑模块白底）：实测 attemptBoth 耗时是 dontInvert 的 2-4 倍
          //（480p/720p/1080p 一致），省下的预算用来支撑 1280 解码画布。
          // 反色兜底：连续 ~1 秒没识别到时，当前帧再用 attemptBoth 试一次。电脑端二维码现状是
          // 恒定黑模块白底（commands.rs 写死 #000000/#ffffff，前端放在白底容器里，深浅主题都不变），
          // 但万一将来出现反色码（深色主题截图、反色打印等）也不会永远扫不出；正常情况下这一步不花时间。
          const fast = jsQR(image.data, w, h, { inversionAttempts: "dontInvert" });
          let code = fast;
          // 自适应间隔的平均窗口只采常规帧（dontInvert）的耗时：反色兜底那一帧（attemptBoth）
          // 含正反两次扫描、本身就慢 2-4 倍，计入平均会让慢机上每秒一次的兜底把间隔顶到上限。
          const fastCostMs = performance.now() - t0;
          const nowMs = performance.now();
          if (!fast && nowMs - lastFallbackMs >= FALLBACK_INTERVAL_MS) {
            lastFallbackMs = nowMs;
            code = jsQR(image.data, w, h, { inversionAttempts: "attemptBoth" });
          }
          // 自适应慢机保护：最近 10 帧常规解码耗时（不含反色兜底帧）的平均 ×2 为间隔，夹在 [140,400]；变了才重启定时器。
          recentCosts.push(fastCostMs);
          if (recentCosts.length > 10) recentCosts.shift();
          const avg = recentCosts.reduce((a, b) => a + b, 0) / recentCosts.length;
          const next = Math.max(DECODE_INTERVAL_MS, Math.min(DECODE_INTERVAL_MAX_MS, Math.round(avg * 2)));
          // 每帧一行纯数字耗时日志（无画面内容），供 logcat 汇总实际间隔与耗时。
          console.log(`[qr] cost=${(performance.now() - t0).toFixed(0)}ms avg=${avg.toFixed(0)}ms interval=${intervalMs}ms gap=${gapMs === null ? "first" : gapMs.toFixed(0)}ms canvas=${w}x${h}`);
          if (next !== intervalMs) {
            intervalMs = next;
            window.clearInterval(timerRef.current!);
            timerRef.current = window.setInterval(tick, intervalMs);
          }
          if (code?.data) {
            doneRef.current = true;
            stopCamera();
            onResultRef.current(code.data);
          }
        };
        timerRef.current = window.setInterval(tick, intervalMs);
      } catch (err) {
        if (cancelled) return;
        const name = (err as DOMException)?.name ?? "";
        if (name === "NotAllowedError" || name === "SecurityError") {
          // 运行时权限被拒（首次拒绝或系统设置里关了相机）
          setPhase("denied");
        } else {
          // NotFoundError：无相机；OverconstrainedError 等：约束不满足/设备异常
          setPhase("failed");
        }
      }
    };

    // 页面 hidden：照旧取消进行中的取流并停相机（退后台不占相机这条不变），但层先不关——
    // 系统权限弹窗出现的一瞬间也会 hidden，弹窗一闪就把层关掉的话，被拒后的「去设置」永远没机会显示。
    // hidden 连续持续超过约 3 秒（用户真的离开/去了系统设置）才关层，与旧行为一致；
    // 更短的 hidden 在 visible 时就地恢复：权限被拒 → phase="denied"（去设置），已授权 → 重新取流继续扫。
    // 注意 Android WebView 退后台会暂停 JS 定时器，所以 visible 事件本身也按已 hidden 时长判定
    //（在 qrHiddenStep 里实现），下面的定时器只是定时器照跑环境下的兜底。
    let hiddenWatch = qrHiddenInit();
    let closeTimer: number | null = null;
    const clearCloseTimer = () => {
      if (closeTimer !== null) {
        window.clearTimeout(closeTimer);
        closeTimer = null;
      }
    };
    const onVisibilityChange = () => {
      const wasHidden = hiddenWatch.hiddenSince !== null;
      const now = Date.now();
      const { state, action } = qrHiddenStep(hiddenWatch, { type: document.hidden ? "hidden" : "visible", at: now });
      hiddenWatch = state;
      if (document.hidden) {
        // cancelled 置 true：迟到的 getUserMedia 结果照样被 start() 里的守卫立刻停掉，不会「相机开着没人管」。
        cancelled = true;
        stopCamera();
        clearCloseTimer();
        closeTimer = window.setTimeout(() => {
          const step = qrHiddenStep(hiddenWatch, { type: "tick", at: Date.now() });
          hiddenWatch = step.state;
          if (step.action === "close") {
            stopCamera();
            onCloseRef.current();
          }
        }, QR_LAYER_HIDDEN_CLOSE_MS);
      } else {
        clearCloseTimer();
        if (action === "close") {
          // hidden 超过约 3 秒：用户真的离开了（或「去设置」把 App 退到了后台），关层，回来再点一次。
          stopCamera();
          onCloseRef.current();
        } else if (wasHidden) {
          // 不足 3 秒的 hidden（权限弹窗等）：就地恢复。cancelled 复位后 start() 重新走一遍
          // getUserMedia——被拒走 catch 的 phase="denied"（去设置），给了就继续扫。
          cancelled = false;
          void start();
        }
      }
    };
    document.addEventListener("visibilitychange", onVisibilityChange);

    void start();
    return () => {
      cancelled = true;
      clearCloseTimer();
      document.removeEventListener("visibilitychange", onVisibilityChange);
      stopCamera();
    };
  }, [stopCamera]);

  return (
    <div className="fixed inset-0 z-[80] bg-black flex flex-col">
      {/* 顶栏：标题 + 关闭 */}
      <div className="shrink-0 flex items-center justify-between px-5 py-4 text-white/90">
        <h2 className="text-base font-semibold">{t("remote.scanTitle")}</h2>
        <button
          type="button"
          onClick={() => {
            stopCamera();
            onClose();
          }}
          className="p-1.5 rounded-lg hover:bg-white/10 transition-colors"
          aria-label={t("common.close")}
        >
          <svg width="18" height="18" viewBox="0 0 18 18" fill="none">
            <path d="M4 4L14 14M14 4L4 14" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
          </svg>
        </button>
      </div>

      {/* 相机画面 + 取景框 */}
      <div className="relative flex-1 min-h-0">
        <video
          ref={videoRef}
          playsInline
          muted
          autoPlay
          className="absolute inset-0 w-full h-full object-cover"
        />
        {phase === "active" && (
          <>
            {/* 四角取景框（纯 CSS，纯视觉） */}
            <div className="absolute inset-0 flex items-center justify-center pointer-events-none">
              <div className="relative w-64 h-64 max-w-[70vw] max-h-[70vw]">
                {["top-0 left-0 border-t-2 border-l-2 rounded-tl-lg", "top-0 right-0 border-t-2 border-r-2 rounded-tr-lg", "bottom-0 left-0 border-b-2 border-l-2 rounded-bl-lg", "bottom-0 right-0 border-b-2 border-r-2 rounded-br-lg"].map((pos) => (
                  <div key={pos} className={`absolute w-10 h-10 border-white/90 ${pos}`} />
                ))}
              </div>
            </div>
            <div className="absolute bottom-8 left-0 right-0 flex flex-col items-center gap-2 pointer-events-none">
              {showCloserHint && (
                <p className="px-4 py-2 rounded-lg bg-white/15 border border-white/25 text-white text-xs font-medium">
                  {t("remote.scanHintCloser")}
                </p>
              )}
              <p className="px-4 py-2 rounded-lg bg-black/60 text-white/85 text-xs">{t("remote.scanHint")}</p>
            </div>
          </>
        )}
        {phase === "starting" && (
          <div className="absolute inset-0 flex flex-col items-center justify-center gap-3 text-white/80 text-xs">
            <span className="w-6 h-6 border-2 border-white/30 border-t-white rounded-full animate-spin" />
            <span>{t("remote.scanStarting")}</span>
          </div>
        )}
        {(phase === "denied" || phase === "failed") && (
          <div className="absolute inset-0 flex flex-col items-center justify-center gap-4 px-8 text-center">
            <p className="text-white/85 text-xs leading-relaxed max-w-xs">
              {phase === "denied" ? t("remote.scanDenied") : t("remote.scanFailed")}
            </p>
            {phase === "denied" && (
              <button
                type="button"
                onClick={() => openAppSettings()}
                className="px-4 py-2 rounded-lg bg-[var(--accent)] hover:bg-[var(--accent-hover)] text-white text-xs font-medium transition-colors"
              >
                {t("remote.scanOpenSettings")}
              </button>
            )}
            <button
              type="button"
              onClick={() => {
                stopCamera();
                onClose();
              }}
              className="px-4 py-2 rounded-lg bg-white/10 hover:bg-white/20 text-white/90 text-xs transition-colors"
            >
              {t("common.close")}
            </button>
          </div>
        )}
      </div>

      {/* 底部：返回键同样会关闭这里（RemoteOffice 的返回键钩子先关扫码）。 */}
      <div className="shrink-0 h-12" aria-hidden="true" />
    </div>
  );
}
